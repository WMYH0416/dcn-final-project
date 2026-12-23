/*
 * Module interfaces and configuration follow the University of Wisconsin
 * skeleton distributed in NYU's finalproject-part4-code.zip. See readme.txt.
 */
package edu.nyu.cs.sdn.apps.loadbalancer;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import edu.nyu.cs.sdn.apps.sps.ShortestPathSwitching;
import edu.wisc.cs.sdn.apps.util.ArpServer;
import edu.wisc.cs.sdn.apps.util.SwitchCommands;
import net.floodlightcontroller.core.FloodlightContext;
import net.floodlightcontroller.core.IFloodlightProviderService;
import net.floodlightcontroller.core.IOFMessageListener;
import net.floodlightcontroller.core.IOFSwitch;
import net.floodlightcontroller.core.IOFSwitchListener;
import net.floodlightcontroller.core.ImmutablePort;
import net.floodlightcontroller.core.module.FloodlightModuleContext;
import net.floodlightcontroller.core.module.FloodlightModuleException;
import net.floodlightcontroller.core.module.IFloodlightModule;
import net.floodlightcontroller.core.module.IFloodlightService;
import net.floodlightcontroller.devicemanager.IDevice;
import net.floodlightcontroller.devicemanager.IDeviceService;
import net.floodlightcontroller.devicemanager.internal.DeviceManagerImpl;
import net.floodlightcontroller.packet.ARP;
import net.floodlightcontroller.packet.Ethernet;
import net.floodlightcontroller.packet.IPv4;
import net.floodlightcontroller.packet.TCP;
import net.floodlightcontroller.util.MACAddress;
import org.openflow.protocol.OFBarrierRequest;
import org.openflow.protocol.OFMatch;
import org.openflow.protocol.OFMessage;
import org.openflow.protocol.OFOXMFieldType;
import org.openflow.protocol.OFPacketIn;
import org.openflow.protocol.OFPacketOut;
import org.openflow.protocol.OFPort;
import org.openflow.protocol.OFType;
import org.openflow.protocol.action.OFAction;
import org.openflow.protocol.action.OFActionOutput;
import org.openflow.protocol.action.OFActionSetField;
import org.openflow.protocol.instruction.OFInstruction;
import org.openflow.protocol.instruction.OFInstructionApplyActions;
import org.openflow.protocol.instruction.OFInstructionGotoTable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Places a pair of NAT rules at the client's edge, ahead of destination routing. */
public final class LoadBalancer implements IFloodlightModule, IOFSwitchListener, IOFMessageListener {
    public static final String MODULE_NAME = LoadBalancer.class.getSimpleName();
    private static final Logger LOG = LoggerFactory.getLogger(MODULE_NAME);
    private static final short PUNT_PRIORITY = 100, FLOW_PRIORITY = 200, IDLE_TIMEOUT = 20;
    private static final int FIN = 1, SYN = 2, RST = 4, ACK = 16;

    private final Map<Integer, LoadBalancerInstance> instances =
            new HashMap<Integer, LoadBalancerInstance>();
    // OVS can still deliver packets from its previous punt path just after a flow mod.
    private final Cache<List<Integer>, Binding> recent = CacheBuilder.newBuilder()
            .maximumSize(4096).expireAfterWrite(2, TimeUnit.SECONDS).build();

    private static final class Binding {
        final int initialSequence, backend, inPort;
        final long switchId;
        final byte[] mac;

        Binding(int seq, int backend, byte[] mac, long switchId, int inPort) {
            this.initialSequence = seq;
            this.backend = backend;
            this.mac = mac;
            this.switchId = switchId;
            this.inPort = inPort;
        }
    }

    private IFloodlightProviderService controller;
    private IDeviceService devices;
    private byte table;

    @Override
    public void init(FloodlightModuleContext context) throws FloodlightModuleException {
        controller = context.getServiceImpl(IFloodlightProviderService.class);
        devices = context.getServiceImpl(IDeviceService.class);
        Map<String, String> config = context.getConfigParams(this);
        try {
            table = Byte.parseByte(config.get("table"));
            for (String entry : config.get("instances").split(";")) {
                String[] fields = entry.trim().split("\\s+");
                if (fields.length != 3) {
                    throw new IllegalArgumentException("Expected VIP, virtual MAC and backend list");
                }
                LoadBalancerInstance instance = new LoadBalancerInstance(
                        fields[0], fields[1], fields[2].split(","));
                if (instances.put(instance.getVirtualIP(), instance) != null) {
                    throw new IllegalArgumentException("Duplicate virtual IP " + fields[0]);
                }
            }
        } catch (RuntimeException e) {
            throw new FloodlightModuleException("Invalid load balancer configuration", e);
        }
    }

    @Override
    public void startUp(FloodlightModuleContext context) throws FloodlightModuleException {
        if ((table & 255) >= (ShortestPathSwitching.table & 255)) {
            throw new FloodlightModuleException("The routing table must follow the load balancer table");
        }
        controller.addOFSwitchListener(this);
        controller.addOFMessageListener(OFType.PACKET_IN, this);
    }

    private OFInstruction route() {
        return new OFInstructionGotoTable(ShortestPathSwitching.table);
    }

    private static OFMatch tcpTo(int destination) {
        OFMatch match = new OFMatch();
        match.setDataLayerType(Ethernet.TYPE_IPv4);
        match.setNetworkProtocol(IPv4.PROTOCOL_TCP);
        match.setField(OFOXMFieldType.IPV4_DST, destination);
        return match;
    }

    private static OFMatch connection(int srcIP, int dstIP, short srcPort, short dstPort) {
        OFMatch match = tcpTo(dstIP);
        match.setField(OFOXMFieldType.IPV4_SRC, srcIP);
        match.setField(OFOXMFieldType.TCP_SRC, srcPort);
        match.setField(OFOXMFieldType.TCP_DST, dstPort);
        return match;
    }

    @Override
    public void switchAdded(long id) {
        IOFSwitch sw = controller.getSwitch(id);
        if (sw == null) {
            return;
        }
        List<OFInstruction> punt = Collections.<OFInstruction>singletonList(
                new OFInstructionApplyActions(Collections.<OFAction>singletonList(
                        new OFActionOutput(OFPort.OFPP_CONTROLLER, (short) 0xffff))));
        for (Integer vip : instances.keySet()) {
            OFMatch arp = new OFMatch();
            arp.setDataLayerType(Ethernet.TYPE_ARP);
            arp.setField(OFOXMFieldType.ARP_OP, ARP.OP_REQUEST);
            arp.setField(OFOXMFieldType.ARP_TPA, vip);
            SwitchCommands.installRule(sw, table, PUNT_PRIORITY, arp, punt);
            SwitchCommands.installRule(sw, table, PUNT_PRIORITY, tcpTo(vip), punt);
        }
        SwitchCommands.installRule(sw, table, SwitchCommands.DEFAULT_PRIORITY,
                new OFMatch(), Collections.singletonList(route()));
    }

    @Override
    public Command receive(IOFSwitch sw, OFMessage msg, FloodlightContext context) {
        if (msg.getType() != OFType.PACKET_IN) {
            return Command.CONTINUE;
        }
        OFPacketIn in = (OFPacketIn) msg;
        Ethernet eth = IFloodlightProviderService.bcStore.get(
                context, IFloodlightProviderService.CONTEXT_PI_PAYLOAD);
        if (eth == null) {
            return Command.CONTINUE;
        }
        if (eth.getPayload() instanceof ARP) {
            return proxyArp(sw, in, eth, (ARP) eth.getPayload());
        }
        if (!(eth.getPayload() instanceof IPv4)) {
            return Command.CONTINUE;
        }
        IPv4 ip = (IPv4) eth.getPayload();
        LoadBalancerInstance instance = instances.get(ip.getDestinationAddress());
        if (instance == null || ip.getProtocol() != IPv4.PROTOCOL_TCP) {
            return Command.CONTINUE;
        }
        if (ip.isFragment() || ip.isTruncated() || !(ip.getPayload() instanceof TCP)) {
            return Command.STOP;
        }
        TCP tcp = (TCP) ip.getPayload();
        int flags = tcp.getFlags();
        int ports = ((tcp.getSourcePort() & 0xffff) << 16) | (tcp.getDestinationPort() & 0xffff);
        List<Integer> key = Arrays.asList(ip.getSourceAddress(), instance.getVirtualIP(), ports);
        if ((flags & (SYN | ACK | FIN | RST)) == SYN) {
            openConnection(sw, in, instance, ip, tcp, key);
        } else {
            Binding binding = recent.getIfPresent(key);
            if (binding != null && binding.switchId == sw.getId() && binding.inPort == in.getInPort()) {
                // Apply the selected translation before resubmission so an old punt cannot recur.
                reinject(sw, in, rewriteActions(false, binding.backend, binding.mac));
            } else if ((flags & RST) == 0) {
                sendReset(sw, in, instance, eth, ip, tcp);
            }
        }
        return Command.STOP;
    }

    private Command proxyArp(IOFSwitch sw, OFPacketIn in, Ethernet eth, ARP request) {
        if (request.getOpCode() != ARP.OP_REQUEST || request.getHardwareType() != ARP.HW_TYPE_ETHERNET
                || request.getProtocolType() != ARP.PROTO_TYPE_IP
                || request.getHardwareAddressLength() != 6 || request.getProtocolAddressLength() != 4) {
            return Command.CONTINUE;
        }
        LoadBalancerInstance instance = instances.get(IPv4.toIPv4Address(request.getTargetProtocolAddress()));
        if (instance == null) {
            return Command.CONTINUE;
        }
        byte[] virtualMAC = instance.getVirtualMAC();
        ARP reply = new ARP().setHardwareType(ARP.HW_TYPE_ETHERNET).setProtocolType(ARP.PROTO_TYPE_IP)
                .setHardwareAddressLength((byte) 6).setProtocolAddressLength((byte) 4).setOpCode(ARP.OP_REPLY)
                .setSenderHardwareAddress(virtualMAC).setSenderProtocolAddress(instance.getVirtualIP())
                .setTargetHardwareAddress(request.getSenderHardwareAddress())
                .setTargetProtocolAddress(request.getSenderProtocolAddress());
        Ethernet frame = replyFrame(eth, virtualMAC);
        frame.setPayload(reply);
        outputPacket(sw, OFPort.OFPP_CONTROLLER.getValue(), in.getInPort(),
                OFPacketOut.BUFFER_ID_NONE, frame.serialize());
        return Command.STOP;
    }

    private static Ethernet replyFrame(Ethernet request, byte[] sourceMAC) {
        return new Ethernet().setEtherType(request.getEtherType()).setSourceMACAddress(sourceMAC)
                .setDestinationMACAddress(request.getSourceMACAddress()).setVlanID(request.getVlanID())
                .setPriorityCode(request.getPriorityCode());
    }

    private byte[] backendMAC(int serverIP) {
        Iterator<? extends IDevice> candidates = devices.queryDevices(null, null, serverIP, null, null);
        while (candidates.hasNext()) {
            IDevice device = candidates.next();
            if (device.getAttachmentPoints().length > 0) {
                return MACAddress.valueOf(device.getMACAddress()).toBytes();
            }
        }
        return null;
    }

    private static List<OFAction> rewriteActions(boolean source, int ip, byte[] mac) {
        OFOXMFieldType ethernet = source ? OFOXMFieldType.ETH_SRC : OFOXMFieldType.ETH_DST;
        OFOXMFieldType network = source ? OFOXMFieldType.IPV4_SRC : OFOXMFieldType.IPV4_DST;
        return Arrays.<OFAction>asList(new OFActionSetField(ethernet, mac), new OFActionSetField(network, ip));
    }

    private List<OFInstruction> rewrite(boolean source, int ip, byte[] mac) {
        return Arrays.<OFInstruction>asList(new OFInstructionApplyActions(rewriteActions(source, ip, mac)), route());
    }

    /** A return packet must pass this switch on its final hop to the client. */
    private synchronized void openConnection(IOFSwitch sw, OFPacketIn in, LoadBalancerInstance instance,
                                              IPv4 ip, TCP tcp, List<Integer> key) {
        int client = ip.getSourceAddress(), vip = instance.getVirtualIP();
        short from = tcp.getSourcePort(), to = tcp.getDestinationPort();
        Binding previous = recent.getIfPresent(key);
        boolean retry = previous != null && tcp.getSequence() == previous.initialSequence;
        int backend = retry ? previous.backend : 0;
        byte[] mac = retry ? previous.mac : null;
        for (int i = 0; mac == null && i < instance.backendCount(); ++i) {
            backend = instance.getNextHostIP();
            mac = backendMAC(backend);
        }
        if (mac == null) {
            return;
        }
        OFMatch reverse = connection(backend, client, to, from);
        if (!SwitchCommands.installRule(sw, table, FLOW_PRIORITY, reverse,
                rewrite(true, vip, instance.getVirtualMAC()), SwitchCommands.NO_TIMEOUT, IDLE_TIMEOUT)) {
            return;
        }
        if (!SwitchCommands.installRule(sw, table, FLOW_PRIORITY, connection(client, vip, from, to),
                rewrite(false, backend, mac), SwitchCommands.NO_TIMEOUT, IDLE_TIMEOUT)) {
            SwitchCommands.removeRules(sw, table, reverse);
            return;
        }
        recent.put(key, new Binding(tcp.getSequence(), backend, mac, sw.getId(), in.getInPort()));
        try {
            // Make both translations visible before re-injecting the original SYN.
            sw.write(new OFBarrierRequest(), null);
            sw.flush();
        } catch (IOException e) {
            LOG.warn("Cannot order rules before the first packet", e);
            return;
        }
        reinject(sw, in, Collections.<OFAction>emptyList());
    }

    private static void reinject(IOFSwitch sw, OFPacketIn in, List<OFAction> rewrite) {
        List<OFAction> actions = new ArrayList<OFAction>(rewrite);
        actions.add(new OFActionOutput(OFPort.OFPP_TABLE));
        byte[] data = in.getBufferId() == OFPacketOut.BUFFER_ID_NONE ? in.getPacketData() : null;
        outputPacket(sw, in.getInPort(), actions, in.getBufferId(), data);
    }

    /** Build the closed-endpoint response using the incoming TCP sequence space. */
    private static void sendReset(IOFSwitch sw, OFPacketIn in, LoadBalancerInstance instance,
                                  Ethernet eth, IPv4 ip, TCP tcp) {
        TCP reset = new TCP().setSourcePort(tcp.getDestinationPort()).setDestinationPort(tcp.getSourcePort());
        if ((tcp.getFlags() & ACK) != 0) {
            reset.setFlags((short) RST).setSequence(tcp.getAcknowledge());
        } else {
            int octets = (ip.getTotalLength() & 0xffff) - 4 * (ip.getHeaderLength() + tcp.getDataOffset());
            if (octets < 0) {
                return;
            }
            if ((tcp.getFlags() & SYN) != 0) { ++octets; }
            if ((tcp.getFlags() & FIN) != 0) { ++octets; }
            reset.setFlags((short) (RST | ACK)).setAcknowledge(tcp.getSequence() + octets);
        }
        IPv4 reply = new IPv4().setSourceAddress(instance.getVirtualIP())
                .setDestinationAddress(ip.getSourceAddress()).setProtocol(IPv4.PROTOCOL_TCP).setTtl((byte) 64);
        reply.setPayload(reset);
        Ethernet frame = replyFrame(eth, instance.getVirtualMAC());
        frame.setPayload(reply);
        outputPacket(sw, OFPort.OFPP_CONTROLLER.getValue(), in.getInPort(),
                OFPacketOut.BUFFER_ID_NONE, frame.serialize());
    }

    private static void outputPacket(IOFSwitch sw, int inPort, int outPort, int buffer, byte[] data) {
        outputPacket(sw, inPort, Collections.<OFAction>singletonList(new OFActionOutput(outPort)), buffer, data);
    }

    private static void outputPacket(IOFSwitch sw, int inPort, List<OFAction> actions, int buffer, byte[] data) {
        OFPacketOut out = new OFPacketOut(data, actions, buffer);
        out.setInPort(inPort);
        out.computeLength();
        try {
            sw.write(out, null);
            sw.flush();
        } catch (IOException e) {
            LOG.warn("Cannot send load balancer packet", e);
        }
    }

    @Override public String getName() { return MODULE_NAME; }
    @Override public Collection<Class<? extends IFloodlightService>> getModuleServices() { return null; }
    @Override public Map<Class<? extends IFloodlightService>, IFloodlightService> getServiceImpls() { return null; }
    @Override public Collection<Class<? extends IFloodlightService>> getModuleDependencies() {
        return Arrays.<Class<? extends IFloodlightService>>asList(
                IFloodlightProviderService.class, IDeviceService.class);
    }
    @Override public boolean isCallbackOrderingPrereq(OFType type, String name) {
        return type == OFType.PACKET_IN
                && (name.equals(DeviceManagerImpl.MODULE_NAME) || name.equals(ArpServer.MODULE_NAME));
    }
    @Override public boolean isCallbackOrderingPostreq(OFType type, String name) {
        return false;
    }
    @Override public void switchRemoved(long id) { }
    @Override public void switchActivated(long id) { }
    @Override public void switchChanged(long id) { }
    @Override public void switchPortChanged(long id, ImmutablePort port, IOFSwitch.PortChangeType type) { }
}
