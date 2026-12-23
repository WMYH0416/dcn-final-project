# Shortest-path switching and distributed TCP load balancing

## 1. Introduction

Clients on one subnet reach a service through a virtual IP address (VIP). A Floodlight load balancer chooses a backend per TCP connection. A separate routing module updates next hops when links or host attachments change, allowing route repair without backend reassignment.

## 2. Related work

Brown University’s *SDNs* (2014) describes per-destination switching and proxy ARP. The University of Wisconsin–Madison’s *Software Defined Networking* (2015) provides the two-table design. New York University’s *Final Project* (2026) specifies the integration environment. TCP resets follow the IETF’s *Transmission Control Protocol* (RFC 9293, Section 3.5.2).

## 3. Design and algorithms

### Shortest paths and broadcast

Each active link direction costs one hop. For each destination switch, the controller searches backward along incoming links using a minimum-priority queue ordered by distance. All hosts attached to that root share the computation.

A link from `u` to `v` qualifies when `d(v) + 1 = d(u)`. The root has one zero-hop path. Each other reachable switch sums its qualifying neighbors’ path counts, counting parallel links separately. Distance strictly decreases, so stable routes cannot loop. Rules match IPv4 and destination MAC. The root forwards to the host port.

Open vSwitch (OVS) 3.1.0 uses one equal-weight `SELECT` bucket per qualifying port. OVS 2.0.2 rejected group actions, so higher-priority TCP rules use low source-port bits. With two outputs, even and odd ports take different branches. Other IPv4 traffic uses the first qualifying port.

A breadth-first search builds a spanning forest over bidirectional links. Switches accept broadcasts only from tree or learned host ports and forward to all other eligible ports. Higher-priority rules send ARP and discovery traffic to the controller.

### Connection handling

Proxy ARP maps each VIP to its virtual MAC address. On a new SYN, the controller selects an attached backend in round-robin order for that VIP. It installs two rules at the client’s edge switch, issues an OpenFlow barrier request and resubmits the SYN. Each rule matches IPv4, TCP, both IP addresses and both ports.

| Packet direction | Table 0 rewrite | Table 1 destination |
| --- | --- | --- |
| Client to VIP | Set destination IP and MAC to the backend’s addresses | Backend |
| Backend to client | Set source IP and MAC to the virtual addresses | Client |

A two-second cache preserves the backend choice for packets already traveling to the controller during setup. Each rule expires after 20 idle seconds. A client resuming an expired connection receives a TCP reset. Incoming resets receive no reset in reply.

## 4. Implementation and experiments

Switches connected to Floodlight over OpenFlow 1.3. Hosts announced addresses through ARP. One Linux environment ran Mininet 2.1.0, OVS 2.0.2 and Java 7. The other ran Mininet 2.3.0, OVS 3.1.0 and Java 8. Measurements combined pings, HTTP responses, switch rules and packet captures.

## 5. Results

### Reachability and recovery

| Experiment | Observation |
| --- | --- |
| One switch, three hosts | Pings succeeded for 0/6 ordered pairs at baseline, 6/6 with routing and 6/6 with both modules. |
| Three-switch triangle | All 6 pairs replied before failure, on the detour and after recovery. The `s1` output toward `h2` changed from 2 to 3 and back to 2. |
| Five-switch cycle | Routes followed `h2` to its new switch and bypassed a removed transit switch. Detaching `h2` withdrew its routes while `h3` remained reachable. |

Across all 4,096 directed simple graphs on four labeled switches, distances, shortest-path counts and first ports agreed with exhaustive enumeration for 65,536 ordered pairs. A chain of 80 stages with two parallel links per stage yielded 2⁸⁰ shortest paths.

### Equal-cost paths and broadcast

In the diamond, `s1` reached `s4` through `s2` or `s3`. Both environments completed 32/32 HTTP connections and 12/12 directed pings per stage. The table counts distinct connections from `h1` to `h4` by output port on `s1`. Consecutive TCP source ports identified each connection in packet captures.

| Link between s1 and s2 | OVS 2.0.2 ports 2 / 3 | OVS 3.1.0 ports 2 / 3 | UDP broadcast sender | Copies per peer |
| --- | ---: | ---: | --- | ---: |
| Intact | 16 / 16 | 22 / 10 | h1 | 1 |
| Down | 0 / 32 | 0 / 32 | h2 | 1 |
| Restored | 16 / 16 | 13 / 19 | h4 | 1 |

### Backend selection and expiration

Six new connections to `10.0.100.1` alternated between `h2` and `h3`. Two connections to `10.0.110.1` reached `h4` and `h6`. The eight connections created 16 translation rules. Two requests on one persistent connection reached `h2`. After 26 idle seconds, the client observed a reset on reuse and the switch held zero translation rules.

In a separate four-switch chain, clients `h1` and `h4` simultaneously used source port 41000 to reach the same VIP on port 80. Both requests from `h1` reached `h2`, and both from `h4` reached `h3`. Each backend saw the correct client IP and port.

All 15 controller callback checks passed, including duplicate SYN handling, queued acknowledgments during setup and reset sequence numbers.

## 6. Conclusion and limitations

Both versions resumed using both branches after recovery. In the triangle, bidirectional probes succeeded 0.52 seconds after each link change. This gives an upper bound on recovery time in that trial. An earlier trial lost a ping during convergence. Equal next-hop weights cannot guarantee equal traffic across complete paths. The design assumes single-homed clients, trusts learned host bindings and lacks service health checks.
