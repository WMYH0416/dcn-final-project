# A small Python 2 check for the Mininet release in the course appliance.
from __future__ import print_function
import sys
import time
from mininet.net import Mininet
from mininet.node import OVSSwitch, RemoteController
from mininet.topo import SingleSwitchTopo
from mininet.util import customConstructor
from mininet.log import setLogLevel

def verify(mode):
    setLogLevel('warning')
    topo = SingleSwitchTopo(k=3)
    switch = customConstructor({'ovsk': OVSSwitch}, 'ovsk,protocols=OpenFlow13')
    net = Mininet(topo=topo, autoSetMacs=True, controller=None, switch=switch)
    net.addController('c0', controller=RemoteController, ip='127.0.0.1', port=6633)
    servers = []
    try:
        net.start()
        time.sleep(5)
        for host in net.hosts:
            host.cmd('arping -q -c 2 -U -I %s-eth0 %s' % (host.name, host.IP()))
        time.sleep(5)
        for host in (net.hosts[1:] if mode == 'combined' else []):
            command = ('mkdir -p /tmp/dcn-www-%s && cd /tmp/dcn-www-%s && '
                       'echo %s > index.html && exec python -m SimpleHTTPServer 80'
                       % (host.name, host.name, host.name))
            servers.append(host.popen(['sh','-c',command], stdout=open('/dev/null','w'), stderr=open('/dev/null','w')))
        if mode == 'combined':
            for host, process in zip(net.hosts[1:], servers):
                for _ in range(150):
                    if process.poll() is not None:
                        raise RuntimeError('HTTP server exited on ' + host.name)
                    sockets = host.cmd('cat /proc/net/tcp').splitlines()[1:]
                    if any(row.split()[1].endswith(':0050') and row.split()[3] == '0A'
                           for row in sockets if len(row.split()) >= 4):
                        break
                    time.sleep(0.1)
                else:
                    raise RuntimeError('HTTP server did not listen on ' + host.name)
        print('NYU Mininet appliance | mode=%s | one switch, three hosts' % mode)
        pairs = []
        for src in net.hosts:
            for dst in net.hosts:
                if src == dst: continue
                reply = src.cmd('ping -n -c 1 -W 1 ' + dst.IP())
                ok = '1 received' in reply or '1 packets received' in reply
                print('%s -> %s: %s' % (src.name, dst.name, 'reply' if ok else 'timeout'))
                pairs.append(ok)
        connected = 100.0 * pairs.count(False) / len(pairs)
        print('Ordered ICMP pairs: 6; loss %.0f%%' % connected)
        client = net.get('h1')
        if mode == 'combined':
            results = [client.cmd('curl -fsS --connect-timeout 3 --max-time 5 http://10.0.100.1/').strip() for _ in range(4)]
            print('Four new HTTP connections: %s' % ', '.join(results))
            print('Virtual IP neighbor: %s' % client.cmd('ip neigh show 10.0.100.1').strip())
            assert results in (['h2','h3','h2','h3'], ['h3','h2','h3','h2']), results
        if mode != 'baseline':
            assert connected == 0, connected
        print('End of check.')
    finally:
        for server in servers:
            server.terminate()
            server.wait()
        net.stop()

if __name__ == '__main__':
    verify(sys.argv[1])
