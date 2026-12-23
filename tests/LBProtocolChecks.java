/*
 * Callback regression harness for the two-table Floodlight course module.
 */
import java.lang.reflect.*;
import java.util.*;
import org.openflow.protocol.*;
import org.openflow.protocol.action.*;
import org.openflow.protocol.instruction.*;
import net.floodlightcontroller.core.*;
import net.floodlightcontroller.core.module.*;
import net.floodlightcontroller.devicemanager.*;
import net.floodlightcontroller.packet.*;
import net.floodlightcontroller.util.MACAddress;
import edu.nyu.cs.sdn.apps.loadbalancer.*;
public class LBProtocolChecks {
    static final List<OFMessage> writes = new ArrayList<OFMessage>();
    static final int client=IPv4.toIPv4Address("10.0.0.1"), vip=IPv4.toIPv4Address("10.0.100.1");
    static final String hc="00:00:00:00:00:01", vm="00:00:01:00:00:01";
    static final byte[] vipMAC=MACAddress.valueOf(vm).toBytes();
    static final LoadBalancer app=new LoadBalancer();
    static int checks=0;
    static <T> T mock(Class<T> c, InvocationHandler h) {
        return c.cast(Proxy.newProxyInstance(c.getClassLoader(),new Class<?>[]{c},h));
    }
    static IOFSwitch sw=mock(IOFSwitch.class, new InvocationHandler() {
        public Object invoke(Object obj, Method m, Object[] a) {
            if ("write".equals(m.getName())) writes.add((OFMessage)a[0]);
            if ("getId".equals(m.getName())) return 1L;
            return null;
        }
    });
    static IDevice device(final int last) {
        return mock(IDevice.class, new InvocationHandler() {
            public Object invoke(Object obj, Method m, Object[] a) {
                if (m.getName().equals("getMACAddress")) return (long)last;
                if (m.getName().equals("getAttachmentPoints")) return new SwitchPort[]{new SwitchPort(2,last)};
                return null;
            }
        });
    }
    static void test(boolean ok,String label) {
        if(!ok) throw new AssertionError(label);
        ++checks;
        System.out.println("PASS " + label);
    }
    static Ethernet tcp(int src, int seq, int ack, int flags, int len) {
        TCP tcp=new TCP().setSourcePort((short)src).setDestinationPort((short)80).setSequence(seq)
                         .setAcknowledge(ack).setFlags((short)flags);
        if(len != 0) tcp.setPayload(new Data(new byte[len]));
        IPv4 ip=new IPv4().setSourceAddress(client).setDestinationAddress(vip)
                          .setProtocol(IPv4.PROTOCOL_TCP).setTtl((byte)64);
        ip.setPayload(tcp);
        Ethernet e=new Ethernet().setSourceMACAddress(hc).setDestinationMACAddress(vm).setEtherType(Ethernet.TYPE_IPv4);
        e.setPayload(ip);
        return e;
    }
    static void inject(Ethernet frame,int buffer) {
        writes.clear();
        byte[] raw=frame.serialize();
        Ethernet copy=(Ethernet)new Ethernet().deserialize(raw,0,raw.length);
        OFMatch m=new OFMatch(); m.setField(OFOXMFieldType.IN_PORT, 7);
        OFPacketIn in=new OFPacketIn().setMatch(m).setBufferId(buffer).setPacketData(raw);
        FloodlightContext c=new FloodlightContext();
        IFloodlightProviderService.bcStore.put(c,IFloodlightProviderService.CONTEXT_PI_PAYLOAD,copy);
        app.receive(sw,in,c);
    }
    static Ethernet response() {
        byte[] raw=((OFPacketOut)writes.get(0)).getPacketData();
        return (Ethernet)new Ethernet().deserialize(raw,0,raw.length);
    }
    static Object field(List<OFMatchField> fields,OFOXMFieldType t) {
        for (OFMatchField f:fields) if(f.getType()==t) return f.getValue();
        return null;
    }
    static Object nat(OFFlowMod flow,OFOXMFieldType t) {
        for (OFAction a:((OFInstructionApplyActions)flow.getInstructions().get(0)).getActions()) {
            OFOXMField f=((OFActionSetField)a).getField();
            if(f.getType()==t) return f.getValue();
        }
        return null;
    }
    static boolean route(OFFlowMod flow) {
        return ((OFInstructionGotoTable)flow.getInstructions().get(flow.getInstructions().size()-1)).getTableId()==1;
    }
    public static void main(String[] args) throws Exception {
        System.out.println("Floodlight module callbacks with serialized Ethernet frames and recording switch");
        IFloodlightProviderService controller = mock(IFloodlightProviderService.class, new InvocationHandler() {
            public Object invoke(Object obj, Method method, Object[] args) {
                return method.getName().equals("getSwitch") ? sw : null;
            }
        });
        IDeviceService devices = mock(IDeviceService.class, new InvocationHandler() {
            public Object invoke(Object obj, Method method, Object[] args) {
                int host = ((Integer) args[2]) & 255;
                return Arrays.asList(device(host)).iterator();
            }
        });
        FloodlightModuleContext c=new FloodlightModuleContext();
        c.addService(IFloodlightProviderService.class,controller); c.addService(IDeviceService.class,devices);
        c.addConfigParam(app,"table","0"); c.addConfigParam(app,"instances","10.0.100.1 "+vm+" 10.0.0.2,10.0.0.3");
        edu.nyu.cs.sdn.apps.sps.ShortestPathSwitching.table = 1;
        app.init(c); app.startUp(c); app.switchAdded(1L);
        test(writes.size()==3 && route((OFFlowMod)writes.get(2)),"switch join: two VIP rules and routing fallback");
        ARP request=new ARP().setHardwareType(ARP.HW_TYPE_ETHERNET).setProtocolType(ARP.PROTO_TYPE_IP)
                .setHardwareAddressLength((byte)6).setProtocolAddressLength((byte)4).setOpCode(ARP.OP_REQUEST)
                .setSenderProtocolAddress(client).setSenderHardwareAddress(MACAddress.valueOf(hc).toBytes())
                .setTargetProtocolAddress(vip).setTargetHardwareAddress(new byte[6]);
        Ethernet arp=new Ethernet().setSourceMACAddress(hc).setDestinationMACAddress("ff:ff:ff:ff:ff:ff").setEtherType(Ethernet.TYPE_ARP);
        arp.setPayload(request); inject(arp,-1);
        Ethernet replyFrame=response(); ARP reply=(ARP)replyFrame.getPayload();
        test(reply.getOpCode()==ARP.OP_REPLY && Arrays.equals(reply.getSenderHardwareAddress(),vipMAC)
                && IPv4.toIPv4Address(reply.getSenderProtocolAddress())==vip
                && IPv4.toIPv4Address(reply.getTargetProtocolAddress())==client,"VIP ARP reply has virtual sender and client target");
        request.setTargetProtocolAddress(IPv4.toIPv4Address("10.0.0.9")); inject(arp,-1);
        test(writes.isEmpty(),"other ARP target is left to course ARP service");
        inject(tcp(50000,100,0,2,0),-1);
        test(writes.size()==4 && writes.get(2) instanceof OFBarrierRequest,"new SYN sends reverse and forward rules before barrier and packet-out");
        OFFlowMod rev=(OFFlowMod)writes.get(0), fwd=(OFFlowMod)writes.get(1);
        int b2=IPv4.toIPv4Address("10.0.0.2"), b3=IPv4.toIPv4Address("10.0.0.3");
        test((Integer)nat(fwd,OFOXMFieldType.IPV4_DST)==b2 && ((byte[])nat(fwd,OFOXMFieldType.ETH_DST))[5]==2
            && (Integer)nat(rev,OFOXMFieldType.IPV4_SRC)==vip && Arrays.equals((byte[])nat(rev,OFOXMFieldType.ETH_SRC),vipMAC),
            "both address pairs rewritten: client to backend, backend to VIP");
        test(fwd.getMatch().getMatchFields().size()==6 && rev.getMatch().getMatchFields().size()==6
             && ((Short)field(fwd.getMatch().getMatchFields(),OFOXMFieldType.TCP_SRC)&65535)==50000
             && (Integer)field(rev.getMatch().getMatchFields(),OFOXMFieldType.IPV4_DST)==client
             && ((Short)field(rev.getMatch().getMatchFields(),OFOXMFieldType.TCP_DST)&65535)==50000,
             "two six-field matches include directional IP and TCP ports");
        test(fwd.getPriority()>100 && fwd.getIdleTimeout()==20 && rev.getIdleTimeout()==20
             && fwd.getHardTimeout()==0 && route(fwd) && route(rev),"both rules idle after 20 s and continue to routing table 1");
        OFPacketOut out=(OFPacketOut) writes.get(3);
        test(out.getInPort()==7 && ((OFActionOutput)out.getActions().get(0)).getPort()==OFPort.OFPP_TABLE.getValue()
            && out.getBufferId()==-1 && out.getPacketData().length>0,"unbuffered first SYN re-enters pipeline at original ingress");
        inject(tcp(50000,101,771,16,0),-1);
        OFPacketOut delayed=(OFPacketOut)writes.get(0);
        test(writes.size()==1 && delayed.getActions().size()==3
             && ((OFActionSetField)delayed.getActions().get(0)).getField().getType()==OFOXMFieldType.ETH_DST
             && (Integer)((OFActionSetField)delayed.getActions().get(1)).getField().getValue()==b2
             && ((OFActionOutput)delayed.getActions().get(2)).getPort()==OFPort.OFPP_TABLE.getValue(),
             "a queued handshake ACK receives its existing backend translation before resubmission");
        inject(tcp(50000,100,0,2,0),-1);
        test((Integer)nat((OFFlowMod)writes.get(1),OFOXMFieldType.IPV4_DST)==b2,"duplicate SYN retains original backend");
        inject(tcp(50001,120,0,2,0),77); out=(OFPacketOut)writes.get(3);
        test((Integer)nat((OFFlowMod)writes.get(1),OFOXMFieldType.IPV4_DST)==b3 && out.getBufferId()==77
                && out.getPacketData()==null,"second connection selects next backend and uses switch buffer");
        inject(tcp(50002,333,912,16,0),-1); TCP reset=(TCP)response().getPayload().getPayload();
        test(reset.getFlags()==4 && reset.getSequence()==912 && reset.getChecksum()!=0,"unmapped ACK receives a checksummed RST with SEQ=SEG.ACK");
        inject(tcp(50003,400,0,1,3),-1); reset=(TCP)response().getPayload().getPayload();
        test(reset.getFlags()==20 && reset.getAcknowledge()==404,"unmapped FIN carrying three bytes receives RST+ACK for four sequence positions");
        inject(tcp(50004,455,0,4,0),-1); test(writes.isEmpty(),"incoming RST receives no RST response");
        Thread.sleep(2200);
        inject(tcp(50000,105,777,16,0),-1);
        reset=(TCP)response().getPayload().getPayload();
        test(reset.getFlags()==4 && reset.getSequence()==777,
             "a new flow miss after the two-second handoff window receives the normal reset");
        System.out.println("Checks passed: " + checks);
        System.exit(0);
    }
}
