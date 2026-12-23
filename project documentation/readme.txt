Assignment 8 — shortest-path switching and distributed TCP load balancing

BUILD AND RUN ON THE COURSE APPLIANCE
1. Boot the NYU Mininet appliance. Place this repository alongside the
   existing ~/floodlight-plus directory, then build it with Ant.
       cd ~/dcn-final-project
       ant clean dist
   The default classpath is ../floodlight-plus/target/floodlight.jar. Override it
   with ant -Dfloodlight.jar=/absolute/path/to/floodlight.jar clean dist if
   necessary. The build uses the course's Java 7-compatible API, retains its
   service providers, and registers the three modules used by the configurations.
2. Start one controller from the repository root.
       java -jar FloodlightWithApps.jar -cf l3routing.prop
   For routing and VIPs together, use:
       java -jar FloodlightWithApps.jar -cf loadbalancer.prop
3. In a separate VM terminal, run the course launcher from its own directory:
       cd ~/openflow
       sudo ./run_mininet.py triangle
   For a single switch with three hosts, use single,3. The controller listens on port 6633.
   Use one controller per network. Restart it when changing configurations.
   For the two default VIPs, see loadbalancer.prop. VIP 10.0.100.1 serves h2/h3;
   10.0.110.1 serves h4/h6 in a topology that contains those hosts. The web
   services must be running at the chosen TCP port. See tests.txt.

BUILD WITH THE UPSTREAM FRAMEWORK
The official image has a prebuilt dependency. To recreate the separate patched
framework used in the newer Mininet test, use this layout and JDK 8 plus Ant:
    cd /path/to/parent
    git clone https://bitbucket.org/sdnhub/floodlight-plus.git floodlight-plus
    git -C floodlight-plus checkout 51b79ecba6c8008670fcd95df0716f8c249beb4c
    cd floodlight-plus
    git apply ../dcn-final-project/course-framework.patch
    ant
    cd ../dcn-final-project
    ant clean dist
course-framework.patch contains the Wisconsin device-learning and ARP match
fixes for this revision. Module registration is handled in build.xml. Ant
produces the executable FloodlightWithApps.jar in the repository root.

PART 3
ShortestPathSwitching receives device, switch, port and link notifications.
It takes a snapshot, excludes disabled ports and computes shortest paths using
unit-weight Dijkstra on incoming links. Each active destination MAC gets an
IPv4 destination-MAC rule of priority 1 in the configured routing table. The
attachment switch sends to the host port. At other switches the outgoing
physical ports lead to successors one hop closer to the attachment switch.
Entries have neither a hard nor an idle timeout. Changes are reconciled
against the cached rules, using a module cookie to scope removals.

RoutingGraph records all equal-cost next ports and counts shortest paths using
BigInteger. A SELECT group distributes a destination's traffic over equal-cost
ports on the newer OVS used in testing. The course's OVS 2.0.x switch rejects
SELECT. For that version the base IPv4 rule selects the first shortest port,
and higher-priority TCP rules use the low bits of the source port. For k
outputs, the next power of two m defines m source-port classes. Class i
selects output i mod k. Both directions are routed independently and each
connection preserves its egress within a stable topology. With two ports,
even and odd client ports take different branches. Topology changes remove
the outdated classes. Equal weighting in a SELECT group is per next hop, so on an asymmetric
graph it need not produce equal traffic on every complete end-to-end path.
For a destination switch, paths strictly decrease in distance to the root.
The priority queue costs O((V+E) log V) per distinct destination switch before
sorting egress lists and emitting per-host rules. The count analysis assumes
unit-cost arithmetic; very large BigInteger counts also incur digit costs.

For broadcasts, a deterministic spanning forest retains reciprocal physical
links and uses known host attachment ports as leaves. Per-ingress rules output
to the other tree and host ports. Non-tree ingress falls back to a drop. ARP,
LLDP and controller discovery frames have higher-priority controller rules.
Host ARP queries use the supplied ArpServer. The routing configuration uses
table 0 alone or table 1 when paired with the load balancer.

PART 4
Each configured VIP has a virtual MAC and independent ordered list of backend
IP addresses. Base rules match TCP to the VIP and ARP requests for it. All
remaining traffic goes to the configured routing table. A client SYN selects
an attached backend in round-robin order, skipping undiscovered addresses.
The two higher-priority rules match Ethernet type, protocol, source and
destination IP, and both TCP ports. The forward rule changes destination MAC/IP
to the backend; the reverse rule restores the virtual source MAC/IP. Each
continues to the routing table. Installing the pair at the client's edge
covers every return packet on its final hop to that client. Duplicate SYNs
during setup reuse a short-lived assignment. A barrier orders the switch
updates before the original SYN is resubmitted to table 0 with its ingress
port. Unbuffered first packets carry the original frame bytes.
Both translations use a 20-second idle timeout. On an unmatched non-SYN TCP
segment to the VIP, the controller returns a standards-based reset; incoming
RSTs are ignored. For two seconds after setup, a bounded handoff cache lets an early segment
that was already sent to the controller continue to the selected backend.
ARP handling is specific to each virtual address. The module
performs no application health checks and assumes single-homed clients.

SOURCES AND ASSISTANCE
- Jean-Claude Franchitti, NYU CSCI-GA.2662-001, Assignment 8 and course image,
  December 2026. NYU's project3 starter acknowledges Brown University and the
  University of Wisconsin. The official Part 4 archive is at
  https://cs.nyu.edu/~jcf/classes/CSCI-GA.2262-001/demos/finalproject-part4-code.zip
- University of Wisconsin–Madison, CS 640, Assignment 5, Spring 2015:
  https://pages.cs.wisc.edu/~agember/cs640/s15/assign5/
  ArpServer.java and SwitchCommands.java come from the NYU project3 distribution
  of the Wisconsin starter. The latter explicitly sets the controller ingress
  port in generated packet-outs. ArpServer lets DeviceManager learn an updated
  attachment before a proxy reply consumes the ARP request. The VIP configuration format, public module
  callbacks and LoadBalancerInstance interface follow the course skeleton.
  Configuration property files are adapted from the starter. The two source
  corrections in course-framework.patch come from its Wisconsin counterpart.
- Brown CS168, Project 4: SDNs, Fall 2014:
  https://cs.brown.edu/courses/cs168/f14/content/projects/sdn.pdf
  InterfaceShortestPathSwitching.java preserves the Brown table-query service
  in the NYU package. The module name, callbacks and destination-MAC contract follow the
  Brown/NYU assignment. RoutingGraph and the graph-to-rule reconciliation were
  written for this project.
- Floodlight-plus, by SDN Hub and upstream Floodlight contributors, supplies
  the controller, packet, OpenFlow and utility libraries; these remain external
  dependencies. TCP reset handling follows RFC 9293 section 3.5.2.

To repeat the two additional course-appliance integration trials, run
    sudo bash tests/mininet/run_appliance_checks.sh all /tmp/dcn-final-acceptance
after building from the repository root. See tests/mininet/README.txt
for the topology, observations and pass conditions of each trial.

During a switch handshake, another topology event can see the switch before
Floodlight finishes clearing its tables. On switchAdded, the routing module
invalidates its installed-state cache for that switch and reapplies its own
rules under its cookie. This allows ARP and link discovery to operate even
when a preliminary installation was erased during the handshake.
