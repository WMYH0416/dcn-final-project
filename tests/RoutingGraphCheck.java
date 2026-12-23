package edu.nyu.cs.sdn.apps.sps;

import java.math.BigInteger;
import java.util.*;

/** Exhaustive four-switch comparison to simple-path enumeration and reciprocal connectivity. */
public final class RoutingGraphCheck {
    private static final int N = 4;
    private static int best, ways;
    private static final Set<Integer> firstPorts = new TreeSet<>();

    private static void enumerate(boolean[][] edges, int here, int dest, int used, int length, int first) {
        if (here == dest) {
            if (length < best) { best = length; ways = 0; firstPorts.clear(); }
            if (length == best) { ways++; if (first >= 0) firstPorts.add(first); }
            return;
        }
        for (int v = 0; v < N; v++) {
            if (edges[here][v] && (used & (1 << v)) == 0)
                enumerate(edges, v, dest, used | (1 << v), length + 1, length == 0 ? v + 1 : first);
        }
    }

    private static boolean[] reach(boolean[][] edges, int start) {
        boolean[] seen = new boolean[N];
        seen[start] = true;
        for (int k = 0; k < N; k++)
            for (int a = 0; a < N; a++)
                for (int b = 0; b < N; b++)
                    if (seen[a] && edges[a][b] && edges[b][a]) seen[b] = true;
        return seen;
    }

    private static void require(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        int graphs = 1 << (N * (N - 1));
        List<Long> nodes = Arrays.asList(0L, 1L, 2L, 3L);
        for (int mask = 0; mask < graphs; mask++) {
            RoutingGraph graph = new RoutingGraph(nodes);
            boolean[][] adjacency = new boolean[N][N];
            int bit = 0;
            for (int a = 0; a < N; a++) for (int b = 0; b < N; b++) {
                if (a == b) continue;
                if ((mask & (1 << bit++)) == 0) continue;
                adjacency[a][b] = true;
                graph.add(a, b + 1, b, a + 1);
            }
            Map<Long, SortedSet<Integer>> forest = graph.broadcastForest();
            boolean[][] tree = new boolean[N][N];
            int forestEdges = 0, components = 0;
            boolean[] counted = new boolean[N];
            for (int a = 0; a < N; a++) {
                for (int port : forest.get((long)a)) {
                    int b = port - 1;
                    require(adjacency[a][b] && adjacency[b][a] && forest.get((long)b).contains(a + 1),
                            "non-reciprocal forest edge");
                    tree[a][b] = true;
                    if (a < b) forestEdges++;
                }
            }
            for (int a = 0; a < N; a++) {
                boolean[] component = reach(adjacency, a);
                require(Arrays.equals(reach(tree, a), component), "forest connectivity");
                if (!counted[a]) {
                    components++;
                    for (int b = 0; b < N; b++) counted[b] |= component[b];
                }
                RoutingGraph.Paths paths = graph.routesTo(a);
                for (int src = 0; src < N; src++) {
                    best = Integer.MAX_VALUE; ways = 0; firstPorts.clear();
                    enumerate(adjacency, src, a, 1 << src, 0, -1);
                    if (ways == 0) { require(!paths.distance.containsKey((long)src), "unreachable"); continue; }
                    require(paths.distance.get((long)src) == best, "distance");
                    require(paths.count.get((long)src).equals(BigInteger.valueOf(ways)), "ECMP count");
                    if (src != a)
                        require(paths.ports.get((long)src).equals(new ArrayList<>(firstPorts)), "next-hop set");
                }
            }
            require(forestEdges == N - components, "cycle in broadcast forest");
        }
        System.out.println("PASS 4096 directed four-switch graphs, all 65536 ordered endpoint pairs");
        System.out.println("PASS minimum distance, exact path count and every equal-cost first port vs exhaustive enumeration");
        System.out.println("PASS broadcast forest reciprocal edges, component coverage and absence of cycles on every graph");

        List<Long> chain = new ArrayList<>();
        for (long i = 0; i <= 80; i++) chain.add(i);
        RoutingGraph parallel = new RoutingGraph(chain);
        for (int i = 0; i < 80; i++)
            for (int p = 1; p <= 2; p++) parallel.add(i, p, i + 1, p + 2);
        require(BigInteger.ONE.shiftLeft(80).equals(parallel.routesTo(80).count.get(0L)), "large multiplicity");
        System.out.println("PASS 80 parallel-link stages, 2^80 shortest paths");
    }
}
