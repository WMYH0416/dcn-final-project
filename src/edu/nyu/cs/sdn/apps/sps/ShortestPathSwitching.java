package edu.nyu.cs.sdn.apps.sps;

import java.io.IOException;
import java.util.*;
import net.floodlightcontroller.core.*;
import net.floodlightcontroller.core.module.*;
import net.floodlightcontroller.devicemanager.*;
import net.floodlightcontroller.linkdiscovery.*;
import net.floodlightcontroller.packet.Ethernet;
import net.floodlightcontroller.routing.Link;
import net.floodlightcontroller.util.MACAddress;
import org.openflow.protocol.*;
import org.openflow.protocol.action.*;
import org.openflow.protocol.instruction.*;
import org.openflow.protocol.statistics.OFDescriptionStatistics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Maintains host routes, equal-cost next hops and a broadcast tree in one OpenFlow table. */
public final class ShortestPathSwitching implements IFloodlightModule, IOFSwitchListener,
        IDeviceListener, ILinkDiscoveryListener, InterfaceShortestPathSwitching {
    public static final String MODULE_NAME = "ShortestPathSwitching";
    public static byte table;
    private static final Logger LOG = LoggerFactory.getLogger(MODULE_NAME);
    private static final long COOKIE = 0x5350530000000001L;
    private static final long BROADCAST_DROP = -1, ARP = -2, LLDP = -3, BSN = -4;
    private static final long PORT_RULE_BASE = -5;
    private static final long BROADCAST_MAC = 0xffffffffffffL;

    private IFloodlightProviderService provider;
    private IDeviceService devices;
    private ILinkDiscoveryService discovery;
    private final Map<Long, SwitchState> installed = new HashMap<>();
    // One group ID per destination, reused on different switches in this controller's range.
    private final Map<Long, Integer> groupIds = new HashMap<>();
    private int nextGroup = 0x53000000;

    private static final class SwitchState {
        final IOFSwitch sw;
        final boolean legacyOvs;
        final Map<Long, List<Integer>> rules = new HashMap<>();
        SwitchState(IOFSwitch sw) {
            this.sw = sw;
            OFDescriptionStatistics desc = sw.getDescriptionStatistics();
            String version = desc == null ? null : desc.getSoftwareDescription();
            // OVS 2.0.x rejects group-mod and group actions on the course appliance.
            legacyOvs = desc != null && "Open vSwitch".equals(desc.getHardwareDescription())
                    && version != null && (version.equals("2.0") || version.startsWith("2.0."));
        }
    }

    @Override public void init(FloodlightModuleContext context) {
        provider = context.getServiceImpl(IFloodlightProviderService.class);
        devices = context.getServiceImpl(IDeviceService.class);
        discovery = context.getServiceImpl(ILinkDiscoveryService.class);
        table = Byte.parseByte(context.getConfigParams(this).get("table"));
    }

    @Override public void startUp(FloodlightModuleContext context) {
        provider.addOFSwitchListener(this);
        devices.addListener(this);
        discovery.addListener(this);
        reconcile();
    }

    /** Derive desired forwarding from authoritative device, port and link snapshots. */
    private synchronized void reconcile() {
        Map<Long, IOFSwitch> switches = new TreeMap<>(provider.getAllSwitchMap());
        installed.keySet().retainAll(switches.keySet());
        RoutingGraph graph = new RoutingGraph(switches.keySet());
        for (Link e : discovery.getLinks().keySet()) {
            IOFSwitch a = switches.get(e.getSrc()), b = switches.get(e.getDst());
            if (a != null && b != null && a.portEnabled(e.getSrcPort()) && b.portEnabled(e.getDstPort()))
                graph.add(e.getSrc(), e.getSrcPort(), e.getDst(), e.getDstPort());
        }
        Map<Long, SortedSet<Integer>> tree = graph.broadcastForest();
        Map<Long, Map<Long, List<Integer>>> desired = new TreeMap<>();
        for (long id : switches.keySet()) {
            Map<Long, List<Integer>> rules = new TreeMap<>();
            List<Integer> controller = Collections.singletonList(OFPort.OFPP_CONTROLLER.getValue());
            rules.put(ARP, controller);
            rules.put(LLDP, controller);
            rules.put(BSN, controller);
            rules.put(BROADCAST_DROP, Collections.<Integer>emptyList());
            desired.put(id, rules);
        }

        Map<Long, RoutingGraph.Paths> byRoot = new HashMap<>();
        for (IDevice host : devices.getAllDevices()) {
            if (host.getIPv4Addresses().length == 0) continue;
            for (SwitchPort ap : host.getAttachmentPoints()) {
                long root = ap.getSwitchDPID();
                int port = ap.getPort();
                IOFSwitch sw = switches.get(root);
                if (sw == null || !sw.portEnabled(port) || graph.isSwitchPort(root, port)) continue;
                tree.get(root).add(port);
                RoutingGraph.Paths paths = byRoot.get(root);
                if (paths == null) {
                    paths = graph.routesTo(root);
                    byRoot.put(root, paths);
                    LOG.debug("Shortest path counts to switch {}: {}", root, paths.count);
                }
                long mac = host.getMACAddress();
                desired.get(root).put(mac, Collections.singletonList(port));
                for (Map.Entry<Long, List<Integer>> next : paths.ports.entrySet())
                    desired.get(next.getKey()).put(mac, next.getValue());
                break;
            }
        }

        for (long id : switches.keySet()) {
            SortedSet<Integer> ports = tree.get(id);
            for (int in : ports) {
                List<Integer> outputs = new ArrayList<>(ports);
                outputs.remove(Integer.valueOf(in));
                desired.get(id).put(PORT_RULE_BASE - in, outputs);
            }
            apply(switches.get(id), desired.get(id));
        }
    }

    private void apply(IOFSwitch sw, Map<Long, List<Integer>> desired) {
        SwitchState state = installed.get(sw.getId());
        try {
            if (state == null || state.sw != sw) {
                // Reconnects may retain data-plane state. Delete only this application's cookie.
                OFFlowMod clean = new OFFlowMod().setCommand(OFFlowMod.OFPFC_DELETE)
                        .setTableId(table).setCookie(COOKIE).setCookieMask(-1L).setMatch(new OFMatch());
                write(sw, clean);
                state = new SwitchState(sw);
                installed.put(sw.getId(), state);
            }
            for (long key : new ArrayList<>(state.rules.keySet())) {
                if (desired.containsKey(key)) continue;
                List<Integer> old = state.rules.get(key);
                write(sw, flow(key, OFFlowMod.OFPFC_DELETE_STRICT, Collections.<OFAction>emptyList()));
                if (isMultipath(key, old)) {
                    if (state.legacyOvs) tcpPaths(sw, key, old, OFFlowMod.OFPFC_DELETE_STRICT);
                    else write(sw, group(groupId(key), OFGroupMod.OFPGC_DELETE, null));
                }
                state.rules.remove(key);
            }
            for (Map.Entry<Long, List<Integer>> entry : desired.entrySet()) {
                long key = entry.getKey();
                List<Integer> ports = entry.getValue(), old = state.rules.get(key);
                if (ports.equals(old)) continue;
                List<OFAction> actions = new ArrayList<>();
                boolean multipath = isMultipath(key, ports);
                boolean hadGroup = !state.legacyOvs && isMultipath(key, old);
                if (multipath && !state.legacyOvs) {
                    int id = groupId(key);
                    if (!hadGroup) write(sw, group(id, OFGroupMod.OFPGC_DELETE, null));
                    write(sw, group(id, hadGroup ? OFGroupMod.OFPGC_MODIFY : OFGroupMod.OFPGC_ADD, ports));
                    actions.add(new OFActionGroup().setGroupId(id));
                } else if (multipath) {
                    actions.add(new OFActionOutput(ports.get(0)));
                } else {
                    for (int p : ports)
                        actions.add(new OFActionOutput(p, p == OFPort.OFPP_CONTROLLER.getValue() ? (short)0xffff : 0));
                }
                write(sw, flow(key, OFFlowMod.OFPFC_ADD, actions));
                if (state.legacyOvs) {
                    if (isMultipath(key, old)) tcpPaths(sw, key, old, OFFlowMod.OFPFC_DELETE_STRICT);
                    if (multipath) tcpPaths(sw, key, ports, OFFlowMod.OFPFC_ADD);
                } else if (hadGroup && !multipath) {
                    write(sw, group(groupId(key), OFGroupMod.OFPGC_DELETE, null));
                }
                state.rules.put(key, ports);
            }
            sw.flush();
        } catch (IOException ex) {
            installed.remove(sw.getId());
            LOG.warn("Unable to update switch " + sw.getId() + "; retrying on the next event", ex);
        }
    }

    private int groupId(long mac) {
        Integer id = groupIds.get(mac);
        if (id == null) {
            id = nextGroup++;
            groupIds.put(mac, id);
        }
        return id;
    }

    private static boolean isMultipath(long key, List<Integer> ports) {
        return key >= 0 && ports != null && ports.size() > 1;
    }

    /** Stable TCP source-port classes override the default single egress on legacy OVS. */
    private static void tcpPaths(IOFSwitch sw, long mac, List<Integer> ports, byte command) throws IOException {
        int slots = 2 * Integer.highestOneBit(ports.size() - 1);
        for (int i = 0; i < slots; i++) {
            List<OFAction> actions = command == OFFlowMod.OFPFC_ADD
                    ? Collections.<OFAction>singletonList(new OFActionOutput(ports.get(i % ports.size())))
                    : Collections.<OFAction>emptyList();
            OFFlowMod rule = flow(mac, command, actions).setPriority((short)2);
            rule.getMatch().setNetworkProtocol((byte)6);
            rule.getMatch().setField(OFOXMFieldType.TCP_SRC, (short)i, (short)(slots - 1));
            write(sw, rule);
        }
    }

    private static OFGroupMod group(int id, short command, List<Integer> ports) {
        List<OFBucket> buckets = new ArrayList<>();
        if (ports != null) {
            for (int port : ports)
                buckets.add(new OFBucket().setWeight((short)1).setWatchPort(OFPort.OFPP_ANY.getValue())
                        .setWatchGroup(OFGroup.OFPG_ANY.getValue())
                        .setActions(Collections.<OFAction>singletonList(new OFActionOutput(port))));
        }
        return new OFGroupMod().setCommand(command).setGroupType(OFGroupMod.OFPGT_SELECT)
                .setGroupId(id).setBuckets(buckets);
    }

    private static OFFlowMod flow(long key, byte command, List<OFAction> actions) {
        OFMatch match = new OFMatch();
        short priority = 1;
        if (key >= 0) {
            match.setDataLayerType(Ethernet.TYPE_IPv4);
            match.setDataLayerDestination(MACAddress.valueOf(key).toBytes());
        } else if (key == ARP || key == LLDP || key == BSN) {
            match.setDataLayerType(key == ARP ? Ethernet.TYPE_ARP : key == LLDP ? Ethernet.TYPE_LLDP : Ethernet.TYPE_BSN);
            priority = 30;
        } else {
            match.setDataLayerDestination(MACAddress.valueOf(BROADCAST_MAC).toBytes());
            priority = 10;
            if (key <= PORT_RULE_BASE) {
                match.setInPort((int)(PORT_RULE_BASE - key));
                priority = 20;
            }
        }
        OFFlowMod rule = new OFFlowMod().setTableId(table).setCookie(COOKIE)
                .setPriority(priority).setCommand(command).setMatch(match);
        if (command == OFFlowMod.OFPFC_DELETE_STRICT) rule.setCookieMask(-1L);
        else if (!actions.isEmpty()) rule.setInstructions(Collections.<OFInstruction>singletonList(
                new OFInstructionApplyActions(actions)));
        return rule;
    }

    private static void write(IOFSwitch sw, OFMessage message) throws IOException {
        message.computeLength();
        sw.write(message, null);
    }

    @Override public Collection<Class<? extends IFloodlightService>> getModuleDependencies() {
        return Arrays.<Class<? extends IFloodlightService>>asList(IFloodlightProviderService.class,
                IDeviceService.class, ILinkDiscoveryService.class);
    }
    @Override public byte getTable() { return table; }
    @Override public Collection<Class<? extends IFloodlightService>> getModuleServices() {
        return Collections.<Class<? extends IFloodlightService>>singleton(InterfaceShortestPathSwitching.class);
    }
    @Override public Map<Class<? extends IFloodlightService>, IFloodlightService> getServiceImpls() {
        return Collections.<Class<? extends IFloodlightService>, IFloodlightService>singletonMap(
                InterfaceShortestPathSwitching.class, this);
    }
    @Override public String getName() { return MODULE_NAME; }
    @Override public boolean isCallbackOrderingPrereq(String type, String name) { return false; }
    @Override public boolean isCallbackOrderingPostreq(String type, String name) { return false; }
    @Override public void deviceAdded(IDevice d) { reconcile(); }
    @Override public void deviceRemoved(IDevice d) { reconcile(); }
    @Override public void deviceMoved(IDevice d) { reconcile(); }
    @Override public void deviceIPV4AddrChanged(IDevice d) { reconcile(); }
    @Override public void deviceVlanChanged(IDevice d) { reconcile(); }
    @Override public synchronized void switchAdded(long id) {
        // A concurrent topology event may see this switch before Floodlight clears its flows.
        // Reinstall our cookie-owned rules after the join handshake, even for the same instance.
        installed.remove(id);
        reconcile();
    }
    @Override public void switchRemoved(long id) { reconcile(); }
    @Override public void switchActivated(long id) { reconcile(); }
    @Override public void switchChanged(long id) { reconcile(); }
    @Override public void switchPortChanged(long id, ImmutablePort port, IOFSwitch.PortChangeType type) { reconcile(); }
    @Override public void linkDiscoveryUpdate(List<LDUpdate> updates) { reconcile(); }
    @Override public void linkDiscoveryUpdate(LDUpdate update) { reconcile(); }
}
