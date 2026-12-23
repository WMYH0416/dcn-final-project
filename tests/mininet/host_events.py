"""Live-switch reconciliation after a host move, transit-switch removal, and host detach."""
from functools import partial
from pathlib import Path
import re
import subprocess
import time
from mininet.log import setLogLevel
from mininet.net import Mininet
from mininet.node import OVSSwitch, RemoteController
from mininet.topo import Topo

def flows(sw):
    return subprocess.check_output(['ovs-ofctl','-O','OpenFlow13','dump-flows',sw], text=True)

def output(sw, host):
    mac = 'dl_dst=00:00:00:00:00:%02x' % host
    for row in flows(sw).splitlines():
        if mac in row and 'cookie=0x5350530000000001' in row:
            result = re.search(r'actions=output:(\d+)', row)
            return int(result.group(1)) if result else -1
    return None

def control_rules_ready(switches):
    for sw in switches:
        controls = [r for r in flows(sw.name).splitlines()
                    if 'cookie=0x5350530000000001' in r and 'priority=30,' in r
                    and 'actions=CONTROLLER' in r]
        if not all(any(token in row for row in controls)
                   for token in (',arp ', 'dl_type=0x88cc', 'dl_type=0x8942')):
            return False
    return True

def await_condition(test, label, seconds=45):
    limit = time.monotonic() + seconds
    while time.monotonic() < limit:
        if test():
            print(label, flush=True)
            return
        time.sleep(.5)
    raise AssertionError(label)

def wait_for_backup_discovery(log_path, seconds=75):
    required = {(1,4), (4,1), (4,5), (5,4), (5,3), (3,5)}
    link_event = re.compile(r'(Link added|Inter-switch link removed): Link '
                            r'\[src=([0-9a-f:]+) outPort=\d+, dst=([0-9a-f:]+),', re.I)
    known = set()
    deadline = time.monotonic() + seconds
    # This file is opened afresh for the controller started for this trial.
    with log_path.open() as log:
        while time.monotonic() < deadline:
            for line in log:
                event = link_event.search(line)
                if event:
                    edge = tuple(int(value.replace(':',''), 16) for value in event.groups()[1:])
                    if event.group(1) == 'Link added':
                        known.add(edge)
                    else:
                        known.discard(edge)
            if required <= known:
                print('Controller discovered both directions of s1--s4--s5--s3 before removing s2.', flush=True)
                return
            time.sleep(.5)
    raise AssertionError('Backup discovery timed out; missing directed links: %s' % sorted(required-known))

def announce(host):
    host.cmd('arping -q -U -c 1 -I %s %s' % (host.defaultIntf().name, host.IP()))

def ping(a,b):
    return '1 received' in a.cmd('ping -n -c 1 -W 1 '+b.IP())

def detach(net, host, sw):
    link = net.linksBetween(host,sw)[0]
    switch_intf = link.intf1 if link.intf1.node == sw else link.intf2
    sw.detach(switch_intf)
    net.delLink(link)

def test(controller_log):
    bsp = Topo()
    for s in range(1,6): bsp.addSwitch('s%d'%s)
    for h in range(1,4): bsp.addLink(bsp.addHost('h%d'%h), 's%d'%h, port2=1)
    for a,pa,b,pb in [(1,2,2,2),(2,3,3,2),(1,3,4,1),(4,2,5,1),(5,2,3,3)]:
        bsp.addLink('s%d'%a,'s%d'%b,port1=pa,port2=pb)
    net = Mininet(topo=bsp,autoSetMacs=True,
                  controller=partial(RemoteController,ip='127.0.0.1',port=6633),
                  switch=partial(OVSSwitch,protocols='OpenFlow13',failMode='secure'))
    try:
        net.start()
        print('Five-switch cycle: s1-s2-s3 and s1-s4-s5-s3',flush=True)
        time.sleep(7)
        await_condition(lambda: control_rules_ready(net.switches),
                        'All five switches have ARP, LLDP and BSN controller rules after joining.')
        for h in net.hosts: announce(h)
        a,b,c = [net['h%d'%h] for h in (1,2,3)]
        s2,s3 = net['s2'],net['s3']
        await_condition(lambda: output('s2',2)==1 and output('s1',3)==2 and ping(a,b),
                        'Initial: h2 attached to s2:1; s1 forwards toward s3 via s2.')
        detach(net,b,s2)
        ln=net.addLink(b,s3,port2=4)
        s3.attach(ln.intf2)
        b.setMAC('00:00:00:00:00:02',intf=ln.intf1)
        b.setIP('10.0.0.2',prefixLen=8,intf=ln.intf1)
        ln.intf1.ifconfig('up')
        def moved():
            announce(b)
            return output('s3',2)==4 and output('s2',2)==3 and ping(a,b)
        await_condition(moved,'Moved h2 to s3:4. Former access switch s2 now forwards h2 traffic toward s3.')
        wait_for_backup_discovery(controller_log)
        s2.stop(deleteIntfs=False)
        await_condition(lambda: output('s1',2)==3 and output('s1',3)==3 and ping(a,b) and ping(a,c),
                        'Removed transit switch s2. s1 changed egress from port 2 to 3; h2 and h3 both reply.')
        detach(net,b,s3)
        await_condition(lambda: output('s1',2) is None and output('s3',2) is None and ping(a,c),
                        'Detached h2. Local and remote h2 routes disappeared; surviving h3 still replies.')
        print('PASS',flush=True)
    finally:
        net.stop()

if __name__ == '__main__':
    setLogLevel('output')
    base=Path('/tmp/dcn-bench')
    controller_log = base/'host-events-controller.log'
    with controller_log.open('w') as log:
        proc=subprocess.Popen([str(base/'java8/bin/java'),'-Xmx384m','-jar','FloodlightWithApps.jar','-cf','l3routing.prop'],cwd=base,stdout=log,stderr=subprocess.STDOUT)
        try:
            def listening():
                if proc.poll() is not None: raise RuntimeError('Floodlight exited; see host-events-controller.log')
                return ':6633 ' in subprocess.check_output(['ss','-lnt'],text=True)
            await_condition(listening,'Controller listening on 6633.',25)
            test(controller_log)
        finally:
            proc.terminate()
            proc.wait(timeout=12)
