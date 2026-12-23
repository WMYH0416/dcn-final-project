Live packet tests

The drivers were run in an isolated Debian 12 guest with Mininet 2.3.0,
Open vSwitch 3.1.0, Java 8, Python 3 and root privileges. The OpenFlow
controller uses TCP port 6633 inside the guest. The topology is entirely
local to that guest. The host-events and extra-credit cases require the
routing configuration. The VIP case uses the two instances and backend
addresses in loadbalancer.prop.

In the guest, copy these test scripts, the runnable FloodlightWithApps.jar
produced by Ant, l3routing.prop and loadbalancer.prop to /tmp/dcn-bench.
Make a Java 8 runtime available as /tmp/dcn-bench/java8/bin/java (a symlink
to an installed JDK 8 or JRE 8 directory works). Install and start Open
vSwitch, and make sure Mininet, iproute2, iputils-arping, ping, curl and
tcpdump are available. Xvfb, xterm, scrot and the DejaVu Sans Mono font
are used only for the terminal captures.

Run each case separately from /tmp/dcn-bench:

    sudo bash launch-trial.sh routing
    sudo bash launch-trial.sh loadbalancer
    sudo bash launch-trial.sh extra
    sudo python3 host_events.py

The first three commands run the controller, execute packet tests in a
terminal, then create a log and a screenshot named for the case. They
also save OpenFlow table snapshots. The fourth command launches its own
controller and checks host movement, host departure, and switch removal.
Each case tears down its local test topology and stops its controller.

Additional tests on the original course appliance
From the repository root, build with ant clean dist. Then run
    sudo bash tests/mininet/run_appliance_checks.sh all /tmp/dcn-final-acceptance
To repeat one case, use dual or diamond in place of all with a fresh output
directory. The launcher starts a separate Floodlight process for each case
and saves its log beside the test log. If a case fails, the launcher returns
a nonzero exit status. Start with port 6633 free and no active Mininet test.

dual_ingress.py opens two overlapping connections from distinct edge switches.
Both clients bind the same local port and issue two requests on their original
socket. Each response identifies both the backend and its observed client.
The driver checks the virtual ARP entry and the forward and reverse flow on
each edge. summary.json and the two raw switch flow tables record these checks.

diamond_recovery.py initializes a four-switch diamond, disconnects a branch,
then restores it. It checks reachability, the actual next-hop set and delivery
of a tagged UDP broadcast in each state. The driver records the traffic on
each branch of the diamond in the test log.

Original release host and switch events
In one terminal, start java -jar FloodlightWithApps.jar -cf l3routing.prop
from the project root. In a second terminal in the same directory, run
    sudo python -u tests/mininet/appliance_events.py --output-dir /tmp/dcn-host-events --controller-port 6633
The test creates five switches, moves h2's attachment, removes the old
transit switch and disconnects h2. The stage snapshots include interfaces,
neighbors and flow tables. The test releases its topology. Stop the first
terminal's controller before launching another case.
