"""Run with sudo inside a Mininet guest, with the course controller listening on 6633."""
import functools
import os
import re
import subprocess
import sys
import time
from pathlib import Path
from mininet.log import setLogLevel
from mininet.net import Mininet
from mininet.node import OVSSwitch, RemoteController
from mininet.topo import Topo

MODE = sys.argv[1]
RESULTS = Path('/tmp/dcn-bench')
VIP = '10.0.100.1'

def show(line=''):
    print(line, flush=True)

def run(*args):
    return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT).strip()

def dump(sw, table=None):
    suffix = [] if table is None else ['table=' + str(table)]
    return run('ovs-ofctl', '-O', 'OpenFlow13', 'dump-flows', sw, *suffix)

def waitfor(fn, message, seconds=70):
    end = time.monotonic() + seconds
    while time.monotonic() < end:
        outcome = fn()
        if outcome:
            return outcome
        time.sleep(.5)
    raise RuntimeError(message)

def flows(sw, label):
    data = dump(sw)
    (RESULTS / f'{MODE}-{sw}-{label}.flows').write_text(data + '\n')
    return data.splitlines()

def make_net():
    topo = Topo()
    nodes = [topo.addSwitch(f's{i}') for i in (1, 2, 3)]
    for i, switch in enumerate(nodes, 1):
        topo.addLink(topo.addHost(f'h{i}'), switch)
    topo.addLink('s1', 's2', port1=2, port2=2)
    topo.addLink('s2', 's3', port1=3, port2=2)
    topo.addLink('s3', 's1', port1=3, port2=3)
    if MODE == 'loadbalancer':
        for i, sw in ((4, 's2'), (6, 's3')):
            topo.addLink(topo.addHost(f'h{i}', ip=f'10.0.0.{i}/8', mac=f'00:00:00:00:00:{i:02x}'), sw)
    return Mininet(topo, autoSetMacs=True, controller=functools.partial(RemoteController, ip='127.0.0.1', port=6633),
                   switch=functools.partial(OVSSwitch, protocols='OpenFlow13', failMode='secure'))

def port_to(sw, host):
    for row in dump(sw).splitlines():
        if f'dl_dst=00:00:00:00:00:{host:02x}' in row or f'nw_dst=10.0.0.{host},' in row:
            match = re.search(r'actions=output:(\d+)', row)
            if match:
                return int(match.group(1))
    return None

def announce(net):
    jobs = [h.popen(['arping', '-c', '2', '-A', '-I', h.defaultIntf().name, h.IP()],
                    stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL) for h in net.hosts]
    for job in jobs:
        job.wait()

def ping_all(net):
    loss = net.pingAll(timeout=2)
    assert loss == 0, f'pingall loss: {loss}'

def converge(net, expected_port):
    started = time.monotonic()
    waitfor(lambda: port_to('s1', 2) == expected_port and port_to('s2', 1) == expected_port,
            'Both directions did not converge to the expected output ports')
    attempts = 0
    for _ in range(20):
        attempts += 1
        # A routed echo checks both directions after the switch tables converge.
        if '1 received' in net['h1'].cmd('ping -n -c 1 -W 1 10.0.0.2'):
            show(f'  bidirectional reachability after {time.monotonic()-started:.2f} s; {attempts} probe(s)')
            return
        time.sleep(.2)
    raise RuntimeError('Bidirectional reachability did not return')

def routing(net):
    show('$ pingall  # all ordered pairs in the triangle')
    ping_all(net)
    assert port_to('s1', 2) == 2
    show('s1 route to h2: output:2 (directly to s2)')
    flows('s1','direct')
    show('$ link s1 s2 down')
    net.configLinkStatus('s1','s2','down')
    converge(net, 3)
    show('s1 route to h2: output:3 (via s3)')
    ping_all(net)
    flows('s1','detour')
    show('$ link s1 s2 up')
    net.configLinkStatus('s1','s2','up')
    converge(net, 2)
    show('s1 route to h2: output:2 (directly to s2)')
    ping_all(net)
    flows('s1','restored')

def loadbalancer(net):
    servers = []
    captures = [h.popen(['tcpdump','--immediate-mode','-n','-U','-s','160','-i',h.defaultIntf().name,'-w',str(RESULTS / ('diag-' + h.name + '.pcap')),'tcp port 80 or arp'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL) for h in net.hosts]
    try:
        for host in net.hosts[1:]:
            servers.append(host.popen(['python3', str(RESULTS / 'keepalive_server.py'), host.name],
                                      stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL))
        for host in net.hosts[1:]:
            waitfor(lambda: ':80 ' in host.cmd('ss -H -ltn'), 'HTTP listener missing on '+host.name, 6)
        src = net['h1']
        time.sleep(.5)
        for host in net.hosts[1:]:
            direct = src.cmd('curl -fsS --noproxy "*" --max-time 6 http://' + host.IP() + '/').strip()
            assert direct == host.name, (host.name, direct)
        show('$ h1 curl http://10.0.100.1/   # six independent TCP connections')
        replies = []
        for i in range(1,7):
            job = src.popen(['curl','-fsS','--noproxy','*','--max-time','6',f'http://{VIP}/'],
                            stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
            out = job.communicate()[0].decode().strip()
            show(f'  connection {i}: {out}')
            if job.returncode:
                for sw in net.switches: flows(sw.name, 'http-failure')
            assert job.returncode == 0, out
            replies.append(out)
        assert set(replies)=={'h2','h3'} and all(a != b for a,b in zip(replies,replies[1:])), replies
        vip2 = '10.0.110.1'
        other = [src.cmd('curl -fsS --noproxy "*" --max-time 6 http://' + vip2 + '/').strip() for _ in range(2)]
        show(f'Second VIP {vip2}: {", ".join(other)}')
        assert set(other) == {'h4','h6'}, other
        show('$ h1 ip neigh show 10.0.100.1')
        neigh = src.cmd('ip neigh show ' + VIP).strip()
        show('  ' + neigh)
        assert '00:00:01:00:00:01' in neigh, neigh
        rows = flows('s1','active')
        rules = [r for r in rows if 'idle_timeout=20' in r and 'tcp' in r]
        assert len(rules)>=12, len(rules)
        show(f's1 table 0: {len(rules)} connection-specific rules; idle_timeout=20 s.')
        for sw in ['s2','s3']: flows(sw,'active')
        test = src.popen(['python3','-u',str(RESULTS / 'idle_client.py'),VIP], stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True)
        for line in test.stdout:
            show(line.rstrip())
        assert test.wait() == 0, 'persistent/idle connection check failed'

        waitfor(lambda:'idle_timeout=20' not in dump('s1'), 'idle rules failed to expire',35)
        flows('s1','idle')
        show('s1 table 0: 0 connection-specific rules after idle expiration.')
    finally:
        servers.extend(captures)
        for p in servers: p.terminate()
        for p in servers: p.wait()

if __name__ == '__main__':
    RESULTS.mkdir(exist_ok=True)
    setLogLevel('output')
    net = make_net()
    try:
        net.start()
        show(f'Mininet / Open vSwitch  |  {MODE.upper()}')
        show('Switch triangle s1--s2--s3--s1 | one client on s1 | servers on s2 and s3')
        waitfor(lambda: all(sw.connected() for sw in net.switches),'switches did not connect')
        time.sleep(5)
        announce(net)
        waitfor(lambda: port_to('s1', 2) == 2,'routing table failed to converge')
        if MODE == 'routing':
            converge(net, 2)
        (routing if MODE == 'routing' else loadbalancer)(net)
        show('PASS')
    finally:
        net.stop()
