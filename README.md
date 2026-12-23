# DCN Final Project

Two Floodlight modules provide shortest-path switching and distributed TCP load balancing on a Mininet network. The controller can reroute traffic after a link failure while keeping each active TCP connection on its assigned backend.

[Technical report](REPORT.md) · [Build and design notes](project%20documentation/readme.txt) · [Test procedures](project%20documentation/tests.txt) · [Limitations and mitigations](project%20documentation/vulnerabilities.txt)

## Packet forwarding

| Configuration | Table 0 | Table 1 |
| --- | --- | --- |
| [Routing](l3routing.prop) | Forward by destination MAC over a shortest path | Unused |
| [Routing with load balancing](loadbalancer.prop) | Resolve virtual addresses, select backends and rewrite TCP flows | Route to the translated destination |

The [routing module](src/edu/nyu/cs/sdn/apps/sps) computes paths with reverse Dijkstra, uses equal-cost next hops and builds a spanning forest for broadcast. The [load balancer](src/edu/nyu/cs/sdn/apps/loadbalancer) selects backends in round-robin order for each virtual IP and installs paired rules with a 20-second idle timeout.

## Build and run

Use a Linux VM with Ant, a compatible JDK, Mininet, Open vSwitch and the Floodlight-plus dependency. The [build notes](project%20documentation/readme.txt) describe the course VM and an alternative build from a specific upstream revision using [the framework patch](course-framework.patch).

From the repository root, build the application and start the controller before launching Mininet.

```sh
ant clean dist
java -jar FloodlightWithApps.jar -cf loadbalancer.prop
```

Ant looks for `../floodlight-plus/target/floodlight.jar`. To use a different location, pass `-Dfloodlight.jar=/path/to/floodlight.jar` to Ant. For routing alone, replace `loadbalancer.prop` with `l3routing.prop`. Run one controller at a time on TCP port 6633.

## Verification

The [test suite](tests) includes Java checks for routing, switch rules and connection handling. The [Mininet instructions](tests/mininet/README.txt) cover live traffic, failover, host movement and concurrent clients. Run the network tests inside an isolated VM.

| Experiment | Observed result |
| --- | --- |
| Four-switch graph enumeration | 4,096 graphs and 65,536 ordered pairs agreed with exhaustive path enumeration |
| Diamond topology, link up, down and restored | All 12 ordered pairs and all 32 HTTP connections succeeded in each state |
| Loop-free broadcast | Each other host received one copy per trial |
| TCP connection reuse | Consecutive requests stayed on one backend. Reuse after 26 idle seconds produced a reset. |

The [report](REPORT.md) compares Open vSwitch 2.0.2 and 3.1.0, including how load distribution changes across versions. The [source notes](project%20documentation/readme.txt) identify the upstream controller, starter code and adaptations.
