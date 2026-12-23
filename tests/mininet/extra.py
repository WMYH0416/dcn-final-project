"""Packet checks for the two optional Part 3 features on a four-switch diamond."""
import functools
import re
import socket
import subprocess
import time
from pathlib import Path
from mininet.log import setLogLevel
from mininet.net import Mininet
from mininet.node import OVSSwitch, RemoteController
from mininet.topo import Topo

def show(line):
    print(line, flush=True)

def ovs(what):
    return subprocess.check_output(['ovs-ofctl','-O','OpenFlow13',what,'s1'], text=True)

def counts(group_id):
    for row in ovs('dump-group-stats').splitlines():
        if re.search(rf'group_id={group_id},',row):
            return [int(n) for n in re.findall(r'bucket\d+:packet_count=(\d+)',row)]
    return []

topo = Topo()
for i in range(1,5):
    topo.addLink(topo.addHost(f'h{i}'),topo.addSwitch(f's{i}'))
for a,b in [(1,2),(1,3),(2,4),(3,4)]:
    topo.addLink(f's{a}',f's{b}')
net = Mininet(topo,autoSetMacs=True,controller=functools.partial(RemoteController,ip='127.0.0.1',port=6633),
              switch=functools.partial(OVSSwitch,protocols='OpenFlow13',failMode='secure'))
setLogLevel('output')
workers=[]
try:
    net.start()
    show('Mininet / Open vSwitch  |  ECMP and broadcast')
    show('Diamond: s1--s2--s4 and s1--s3--s4; one host per switch.')
    time.sleep(7)
    for h in net.hosts:
        h.cmd(f'arping -c 1 -A -I {h.defaultIntf().name} {h.IP()}')
    group_id=None
    for _ in range(40):
        for row in ovs('dump-flows').splitlines():
            if 'dl_dst=00:00:00:00:00:04' in row and 'actions=group:' in row:
                group_id=int(row.rsplit(':',1)[1])
                break
        if group_id is not None: break
        time.sleep(1)
    assert group_id is not None, 'No SELECT route from h1 to h4'
    desc=next(r.strip() for r in ovs('dump-groups').splitlines() if f'group_id={group_id},' in r)
    assert 'type=select' in desc and desc.count('actions=output:') == 2, desc
    show(f's1 route to h4: group {group_id} (SELECT), two next hops.')
    show('  '+', '.join(re.findall(r'actions=output:\d+',desc)))
    before=counts(group_id)
    server=net['h4'].popen(['python3','/tmp/dcn-bench/keepalive_server.py','h4'],stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
    workers.append(server)
    time.sleep(.5)
    show('h1 -> h4: 32 independent HTTP connections')
    for i in range(32):
        answer=net['h1'].cmd("curl -fsS --noproxy '*' --max-time 3 http://10.0.0.4/").strip()
        assert answer=='h4', answer
    time.sleep(1)
    after=counts(group_id)
    deltas=[cur-prev for cur,prev in zip(after,before)]
    show(f'  SELECT bucket packet-count increases: {deltas}')
    assert len(deltas)==2 and min(deltas)>0
    folder=Path('/tmp/dcn-bench')
    (folder/'extra-s1.groups').write_text(ovs('dump-groups') + ovs('dump-group-stats'))
    (folder/'extra-s1.flows').write_text(ovs('dump-flows'))
    listen = """import socket,time
s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM)
s.bind(('',45261))
s.settimeout(.3)
n=0
end=time.monotonic()+3
while time.monotonic()<end:
    try:
        data,peer=s.recvfrom(1024)
        if data==b'dcn-broadcast': n+=1
    except socket.timeout: pass
print(n)"""
    receivers=[h.popen(['python3','-c',listen],stdout=subprocess.PIPE,text=True) for h in net.hosts[1:]]
    workers += receivers
    time.sleep(.5)
    net['h1'].cmd("""python3 -c "import socket; s=socket.socket(socket.AF_INET,socket.SOCK_DGRAM); s.setsockopt(socket.SOL_SOCKET,socket.SO_BROADCAST,1); s.sendto(b'dcn-broadcast',('10.255.255.255',45261))" """)
    received=[int(p.communicate(timeout=5)[0].strip()) for p in receivers]
    show('h1 sent one UDP broadcast on the cyclic topology.')
    show('  deliveries observed over 3 s: '+', '.join(f'h{i}={n}' for i,n in enumerate(received,2)))
    assert received==[1,1,1], received
    show('PASS')
finally:
    for p in workers:
        if p.poll() is None: p.terminate()
    for p in workers: p.wait()
    net.stop()
