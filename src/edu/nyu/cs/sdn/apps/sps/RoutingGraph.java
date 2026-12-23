package edu.nyu.cs.sdn.apps.sps;

import java.math.BigInteger;
import java.util.*;

/** Directed unit-cost switch graph. A physical port identifies an individual link. */
final class RoutingGraph {
    private static final class Edge {
        final long from, to;
        final int port, remotePort;
        Edge(long from, int port, long to, int remotePort) {
            this.from = from;
            this.port = port;
            this.to = to;
            this.remotePort = remotePort;
        }
    }

    static final class Paths {
        final Map<Long, Integer> distance = new HashMap<>();
        final Map<Long, BigInteger> count = new HashMap<>();
        final Map<Long, List<Integer>> ports = new HashMap<>();
    }

    private static final class Visit implements Comparable<Visit> {
        final long node;
        final int distance;
        Visit(long node, int distance) { this.node = node; this.distance = distance; }
        public int compareTo(Visit other) {
            int byDistance = Integer.compare(distance, other.distance);
            return byDistance != 0 ? byDistance : Long.compare(node, other.node);
        }
    }

    private final Map<Long, SortedMap<Integer, Edge>> outgoing = new TreeMap<>();
    private final Map<Long, List<Edge>> incoming = new HashMap<>();

    RoutingGraph(Collection<Long> switches) {
        for (long sw : switches) {
            outgoing.put(sw, new TreeMap<Integer, Edge>());
            incoming.put(sw, new ArrayList<Edge>());
        }
    }

    void add(long from, int port, long to, int remotePort) {
        if (from == to || !outgoing.containsKey(from) || !outgoing.containsKey(to)) return;
        Edge e = new Edge(from, port, to, remotePort);
        Edge old = outgoing.get(from).put(port, e);
        if (old != null) incoming.get(old.to).remove(old);
        incoming.get(to).add(e);
    }

    /** Reverse Dijkstra. All shortest successors finish before their predecessor. */
    Paths routesTo(long root) {
        Paths p = new Paths();
        PriorityQueue<Visit> queue = new PriorityQueue<>();
        p.distance.put(root, 0);
        p.count.put(root, BigInteger.ONE);
        queue.add(new Visit(root, 0));
        while (!queue.isEmpty()) {
            Visit v = queue.remove();
            if (v.distance != p.distance.get(v.node)) continue;
            for (Edge e : incoming.get(v.node)) {
                int next = v.distance + 1;
                Integer old = p.distance.get(e.from);
                if (old == null || next < old) {
                    p.distance.put(e.from, next);
                    p.count.put(e.from, BigInteger.ZERO);
                    p.ports.put(e.from, new ArrayList<Integer>());
                    queue.add(new Visit(e.from, next));
                }
                if (next == p.distance.get(e.from)) {
                    p.ports.get(e.from).add(e.port);
                    p.count.put(e.from, p.count.get(e.from).add(p.count.get(v.node)));
                }
            }
        }
        for (List<Integer> ports : p.ports.values()) Collections.sort(ports);
        return p;
    }

    /** Deterministic BFS forest; only reciprocal physical links can carry a broadcast. */
    Map<Long, SortedSet<Integer>> broadcastForest() {
        Map<Long, SortedSet<Integer>> tree = new HashMap<>();
        for (long sw : outgoing.keySet()) tree.put(sw, new TreeSet<Integer>());
        Set<Long> seen = new HashSet<>();
        Queue<Long> queue = new ArrayDeque<>();
        for (long root : outgoing.keySet()) {
            if (!seen.add(root)) continue;
            queue.add(root);
            while (!queue.isEmpty()) {
                long sw = queue.remove();
                for (Edge e : outgoing.get(sw).values()) {
                    Edge back = outgoing.get(e.to).get(e.remotePort);
                    if (back == null || back.to != sw || back.remotePort != e.port) continue;
                    if (!seen.add(e.to)) continue;
                    tree.get(sw).add(e.port);
                    tree.get(e.to).add(e.remotePort);
                    queue.add(e.to);
                }
            }
        }
        return tree;
    }

    boolean isSwitchPort(long sw, int port) {
        if (outgoing.get(sw).containsKey(port)) return true;
        for (Edge e : incoming.get(sw)) if (e.remotePort == port) return true;
        return false;
    }
}
