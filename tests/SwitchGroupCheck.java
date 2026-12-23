package edu.nyu.cs.sdn.apps.sps;

import java.lang.reflect.*;
import java.nio.ByteBuffer;
import java.util.*;
import net.floodlightcontroller.core.IOFSwitch;
import org.openflow.protocol.*;
import org.openflow.protocol.action.*;
import org.openflow.protocol.instruction.*;
import org.openflow.protocol.statistics.OFDescriptionStatistics;

/** Verify the order, scope and wire lengths of actual OpenFlow messages across ECMP changes. */
public final class SwitchGroupCheck {
    private static final long MAC = 42;
    private static final class Capture implements InvocationHandler {
        final List<OFMessage> messages = new ArrayList<>();
        final OFDescriptionStatistics description;
        Capture() { this("3.1.0"); }
        Capture(String version) {
            description = new OFDescriptionStatistics().setHardwareDescription("Open vSwitch")
                    .setSoftwareDescription(version);
        }
        public Object invoke(Object proxy, Method method, Object[] args) {
            if (method.getName().equals("getId")) return 1L;
            if (method.getName().equals("getDescriptionStatistics")) return description;
            if (method.getName().equals("flush")) return null;
            if (!method.getName().equals("write")) throw new AssertionError(method);
            OFMessage m = (OFMessage)args[0];
            ByteBuffer wire = ByteBuffer.allocate(m.getLengthU());
            m.writeTo(wire);
            check(wire.position() == m.getLengthU() && (wire.getShort(2) & 0xffff) == wire.position());
            messages.add(m);
            return null;
        }
        IOFSwitch asSwitch() {
            return (IOFSwitch)Proxy.newProxyInstance(IOFSwitch.class.getClassLoader(),
                    new Class<?>[]{IOFSwitch.class}, this);
        }
        OFMessage next() { return messages.remove(0); }
        boolean empty() { return messages.isEmpty(); }
    }

    private static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    private static void apply(ShortestPathSwitching sps, IOFSwitch sw, Integer... ports) throws Exception {
        Map<Long, List<Integer>> desired = new HashMap<>();
        if (ports.length > 0) desired.put(MAC, Arrays.asList(ports));
        Method m = ShortestPathSwitching.class.getDeclaredMethod("apply", IOFSwitch.class, Map.class);
        m.setAccessible(true);
        m.invoke(sps, sw, desired);
    }
    private static OFFlowMod flow(Capture c, byte cmd) {
        return flow(c, cmd, 1);
    }
    private static OFFlowMod flow(Capture c, byte cmd, int priority) {
        OFFlowMod f = (OFFlowMod)c.next();
        check(f.getCommand() == cmd && f.getTableId() == 1);
        if (cmd == OFFlowMod.OFPFC_DELETE || cmd == OFFlowMod.OFPFC_DELETE_STRICT) {
            check(f.getCookie() != 0 && f.getCookieMask() == -1L);
        }
        if (cmd != OFFlowMod.OFPFC_DELETE) {
            check(f.getPriority() == priority && f.getMatch().getDataLayerType() == OFMatch.ETH_TYPE_IPV4);
            check(f.getMatch().getDataLayerDestination()[5] == MAC);
            check(f.getIdleTimeout() == 0 && f.getHardTimeout() == 0);
        }
        return f;
    }
    private static OFAction action(Capture c) {
        OFFlowMod f = flow(c, OFFlowMod.OFPFC_ADD);
        return ((OFInstructionApplyActions)f.getInstructions().get(0)).getActions().get(0);
    }
    private static void slots(Capture c, byte cmd, int... outputs) {
        for (int i = 0; i < outputs.length; i++) {
            OFFlowMod f = flow(c, cmd, 2);
            OFMatch match = f.getMatch();
            check(match.getNetworkProtocol() == 6);
            check((((Number)match.getMatchFieldValue(OFOXMFieldType.TCP_SRC)).intValue() & 0xffff) == i);
            check((((Number)match.getMatchFieldMask(OFOXMFieldType.TCP_SRC)).intValue() & 0xffff) == outputs.length - 1);
            if (cmd == OFFlowMod.OFPFC_ADD) {
                List<OFAction> actions = ((OFInstructionApplyActions)f.getInstructions().get(0)).getActions();
                check(actions.size() == 1 && ((OFActionOutput)actions.get(0)).getPort() == outputs[i]);
            }
        }
    }
    private static int group(Capture c, short cmd, Integer... ports) {
        OFGroupMod g = (OFGroupMod)c.next();
        check(g.getCommand() == cmd && g.getGroupType() == OFGroupMod.OFPGT_SELECT);
        check(g.getBuckets().size() == ports.length);
        for (int i = 0; i < ports.length; i++) {
            OFBucket b = g.getBuckets().get(i);
            check(b.getWeight() == 1 && ((OFActionOutput)b.getActions().get(0)).getPort() == ports[i]);
        }
        return g.getGroupId();
    }
    public static void main(String[] args) {
        // The course JAR starts a non-daemon logger even in a standalone test.
        try {
            checkTransitions();
            checkLegacyTransitions();
            checkHandshakeClear();
        } catch (Throwable failure) {
            failure.printStackTrace();
            System.exit(1);
        }
        System.exit(0);
    }

    private static void service(ShortestPathSwitching sps, String fieldName,
                                final String getter, final Object snapshot) throws Exception {
        Field field = ShortestPathSwitching.class.getDeclaredField(fieldName);
        Class<?> type = field.getType();
        Object stub = Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, new InvocationHandler() {
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (getter.equals(method.getName())) return snapshot;
                throw new AssertionError(method);
            }
        });
        field.setAccessible(true);
        field.set(sps, stub);
    }

    private static void checkHandshakeClear() throws Exception {
        ShortestPathSwitching sps = new ShortestPathSwitching();
        Capture c = new Capture();
        service(sps, "provider", "getAllSwitchMap", Collections.singletonMap(1L, c.asSwitch()));
        service(sps, "devices", "getAllDevices", Collections.emptyList());
        service(sps, "discovery", "getLinks", Collections.emptyMap());
        sps.switchChanged(1L); // A topology event sees the switch before its join notification.
        check(c.messages.size() == 5);
        c.messages.clear(); // Floodlight's handshake clears the initial physical table.
        sps.switchAdded(1L);
        OFFlowMod clean = flow(c, OFFlowMod.OFPFC_DELETE);
        Set<Integer> controlTypes = new HashSet<>();
        boolean broadcastDrop = false;
        while (!c.empty()) {
            OFFlowMod f = (OFFlowMod)c.next();
            check(f.getCookie() == clean.getCookie() && f.getCommand() == OFFlowMod.OFPFC_ADD);
            if (f.getPriority() == 30) {
                controlTypes.add(f.getMatch().getDataLayerType() & 0xffff);
                OFActionOutput out = (OFActionOutput)((OFInstructionApplyActions)
                        f.getInstructions().get(0)).getActions().get(0);
                check(out.getPort() == OFPort.OFPP_CONTROLLER.getValue());
            } else {
                check(f.getPriority() == 10);
                broadcastDrop = true;
            }
        }
        check(broadcastDrop && controlTypes.equals(new HashSet<>(Arrays.asList(0x0806, 0x88cc, 0x8942))));
        sps.switchChanged(1L);
        check(c.empty());
        System.out.println("PASS same-switch join after handshake clear replays ARP, LLDP, BSN and broadcast drop");
    }

    private static void checkLegacyTransitions() throws Exception {
        ShortestPathSwitching sps = new ShortestPathSwitching();
        Capture c = new Capture("2.0.2");
        IOFSwitch sw = c.asSwitch();
        apply(sps, sw, 2, 4);
        flow(c, OFFlowMod.OFPFC_DELETE);
        check(((OFActionOutput)action(c)).getPort() == 2);
        slots(c, OFFlowMod.OFPFC_ADD, 2, 4);
        apply(sps, sw, 2, 4);
        check(c.empty());
        apply(sps, sw, 3, 5, 7);
        check(((OFActionOutput)action(c)).getPort() == 3);
        slots(c, OFFlowMod.OFPFC_DELETE_STRICT, 2, 4);
        slots(c, OFFlowMod.OFPFC_ADD, 3, 5, 7, 3);
        apply(sps, sw, 7);
        check(((OFActionOutput)action(c)).getPort() == 7);
        slots(c, OFFlowMod.OFPFC_DELETE_STRICT, 3, 5, 7, 3);
        apply(sps, sw, 7, 9);
        check(((OFActionOutput)action(c)).getPort() == 7);
        slots(c, OFFlowMod.OFPFC_ADD, 7, 9);
        apply(sps, sw);
        flow(c, OFFlowMod.OFPFC_DELETE_STRICT);
        slots(c, OFFlowMod.OFPFC_DELETE_STRICT, 7, 9);
        check(c.empty());
        System.out.println("PASS OVS 2.0.2 TCP parity, three egresses, mask replacement, demotion and destination deletion");
    }

    private static void checkTransitions() throws Exception {
        ShortestPathSwitching sps = new ShortestPathSwitching();
        ShortestPathSwitching.table = 1;
        check(sps.getModuleServices().contains(InterfaceShortestPathSwitching.class));
        check(sps.getServiceImpls().get(InterfaceShortestPathSwitching.class) == sps);
        check(((InterfaceShortestPathSwitching)sps).getTable() == 1);
        System.out.println("PASS Brown starter service registration and configured routing table getter");
        Capture c = new Capture();
        IOFSwitch sw = c.asSwitch();
        apply(sps, sw, 2, 3);
        flow(c, OFFlowMod.OFPFC_DELETE);
        int id = group(c, OFGroupMod.OFPGC_DELETE);
        check(group(c, OFGroupMod.OFPGC_ADD, 2, 3) == id);
        check(((OFActionGroup)action(c)).getGroupId() == id && c.empty());
        apply(sps, sw, 2, 3);
        check(c.empty());
        apply(sps, sw, 2, 4);
        check(group(c, OFGroupMod.OFPGC_MODIFY, 2, 4) == id);
        check(((OFActionGroup)action(c)).getGroupId() == id && c.empty());
        apply(sps, sw, 4);
        check(((OFActionOutput)action(c)).getPort() == 4 && group(c, OFGroupMod.OFPGC_DELETE) == id && c.empty());
        apply(sps, sw);
        flow(c, OFFlowMod.OFPFC_DELETE_STRICT);
        check(c.empty());
        apply(sps, sw, 7, 8);
        check(group(c, OFGroupMod.OFPGC_DELETE) == id);
        check(group(c, OFGroupMod.OFPGC_ADD, 7, 8) == id);
        check(((OFActionGroup)action(c)).getGroupId() == id && c.empty());
        apply(sps, sw);
        flow(c, OFFlowMod.OFPFC_DELETE_STRICT);
        check(group(c, OFGroupMod.OFPGC_DELETE) == id && c.empty());
        Capture reconnect = new Capture();
        apply(sps, reconnect.asSwitch(), 9);
        flow(reconnect, OFFlowMod.OFPFC_DELETE);
        check(((OFActionOutput)action(reconnect)).getPort() == 9 && reconnect.empty());
        System.out.println("PASS SELECT add, unchanged-state no-op, modify, demotion to single output, deletion and re-add");
        System.out.println("PASS deleting a host removes its flow before removing the group; reconnect cleans only owned flows");
        System.out.println("PASS all emitted messages serialize to declared wire lengths; table, priority, timeouts and cookie masks verified");
    }
}
