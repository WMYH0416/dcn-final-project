"""Check host migration, transit-switch removal, and host detachment on the course appliance."""
from __future__ import print_function

import argparse
from functools import partial
import os
import re
import subprocess
import sys
import time

from mininet.log import setLogLevel
from mininet.net import Mininet
from mininet.node import OVSSwitch, RemoteController
from mininet.topo import Topo

SWITCHES = ('s1', 's2', 's3', 's4', 's5')
ROUTING_COOKIE = 'cookie=0x5350530000000001'
HOST_ROUTE = re.compile(r'dl_dst=00:00:00:00:00:([0-9a-f]{2})[^ ]* actions=output:(\d+)')
PING_REPLY = re.compile(r'\b1 (?:packets? )?received\b')
CLOCK = getattr(time, 'monotonic', time.time)


def log(message):
    print(message)
    sys.stdout.flush()


def command(*args):
    return subprocess.check_output(list(args), stderr=subprocess.STDOUT).decode('ascii', 'replace')


def vsctl(*args):
    return command('ovs-vsctl', *args)


def ofctl(*args):
    return command('ovs-ofctl', '-O', 'OpenFlow13', *args)


def bridges():
    return set(vsctl('list-br').splitlines())


def port_number(interface):
    return int(vsctl('get', 'Interface', interface, 'ofport').strip())


def host_routes(switch):
    targets = {}
    for row in ofctl('dump-flows', switch).splitlines():
        if ROUTING_COOKIE in row and ',ip,' in row:
            match = HOST_ROUTE.search(row)
            if match:
                targets[int(match.group(1), 16)] = int(match.group(2))
    return targets


def snapshot(net, directory, stage):
    with open(os.path.join(directory, stage + '.txt'), 'w') as output:
        output.write(vsctl('show'))
        for switch in sorted(bridges().intersection(SWITCHES)):
            output.write(ofctl('show', switch))
            output.write(ofctl('dump-flows', switch))
        for host in net.hosts:
            output.write(host.name + '\n')
            output.write(host.cmd('ip addr show'))
            output.write(host.cmd('ip neigh show'))


def announce(host):
    host.cmd('arping -q -U -c 1 -I %s %s' % (host.defaultIntf().name, host.IP()))


def ping(source, destination):
    response = source.cmd('env LC_ALL=C ping -n -c 1 -W 1 ' + destination.IP())
    return bool(PING_REPLY.search(response))


def check_stage(net, directory, stage, expected, probes, moved_host=None):
    deadline = CLOCK() + 65
    last = None
    while CLOCK() < deadline:
        if moved_host is not None:
            announce(moved_host)
        tables = {switch: host_routes(switch) for switch in set(sw for sw, _ in expected)}
        seen = {(sw, host): tables[sw].get(host) for sw, host in expected}
        packets = {(src.name, dst.name): ping(src, dst) for src, dst in probes}
        sample = sorted(seen.items()), sorted(packets.items())
        if sample != last:
            log('%s observed routes %s; ICMP %s' % (stage, sample[0], sample[1]))
            last = sample
        if seen == expected and all(packets.values()):
            snapshot(net, directory, stage)
            log('PASS ' + stage)
            return
        time.sleep(.75)
    snapshot(net, directory, stage + '-timeout')
    raise RuntimeError('%s timed out; expected routes %s' % (stage, sorted(expected.items())))


def topology():
    topo = Topo()
    for name in SWITCHES:
        topo.addSwitch(name)
    for index in range(1, 4):
        topo.addLink(topo.addHost('h%d' % index), 's%d' % index, port2=1)
    for left, left_port, right, right_port in [(1, 2, 2, 2), (2, 3, 3, 2), (1, 3, 4, 1),
                                              (4, 2, 5, 1), (5, 2, 3, 3)]:
        topo.addLink('s%d' % left, 's%d' % right, port1=left_port, port2=right_port)
    return topo


def verify(directory, controller_port):
    busy = bridges().intersection(SWITCHES)
    if busy:
        raise RuntimeError('Test switch names already in use: ' + ', '.join(sorted(busy)))
    if not os.path.isdir(directory):
        os.makedirs(directory)
    net = Mininet(topo=topology(), build=False, controller=None, autoSetMacs=True,
                  switch=partial(OVSSwitch, protocols='OpenFlow13', failMode='secure'))
    try:
        net.addController('c0', controller=RemoteController, ip='127.0.0.1', port=controller_port)
        net.build()
        net.start()
        time.sleep(6)
        h1, h2, h3 = [net.get('h%d' % n) for n in (1, 2, 3)]
        for host in net.hosts:
            announce(host)
        direct = port_number('s1-eth2')
        alternate = port_number('s1-eth3')
        former = port_number('s2-eth1')
        toward_s3 = port_number('s2-eth3')
        local_h3 = port_number('s3-eth1')
        active = [(h1, h2), (h2, h1), (h1, h3), (h3, h1)]
        check_stage(net, directory, '01-initial', {
            ('s2', 2): former, ('s1', 2): direct, ('s1', 3): direct, ('s3', 3): local_h3,
            ('s4', 3): port_number('s4-eth2'), ('s5', 3): port_number('s5-eth2')}, active)

        # Move the switch-side veth while retaining the host's original interface, IP and MAC.
        vsctl('del-port', 's2', 's2-eth1')
        vsctl('add-port', 's3', 's2-eth1')
        moved = port_number('s2-eth1')
        log('h2 moved from s2:%d to s3:%d' % (former, moved))
        check_stage(net, directory, '02-moved', {
            ('s3', 2): moved, ('s2', 2): toward_s3, ('s1', 2): direct, ('s1', 3): direct}, active, h2)

        vsctl('del-br', 's2')
        if 's2' in bridges():
            raise RuntimeError('Transit switch s2 still exists')
        check_stage(net, directory, '03-removed-transit', {
            ('s1', 2): alternate, ('s1', 3): alternate, ('s3', 2): moved, ('s3', 3): local_h3}, active)

        vsctl('del-port', 's3', 's2-eth1')
        h2.cmd('ip link set h2-eth0 down')
        check_stage(net, directory, '04-detached', {
            ('s1', 2): None, ('s3', 2): None, ('s1', 3): alternate, ('s3', 3): local_h3}, [(h1, h3), (h3, h1)])
    finally:
        net.stop()
    log('PASS all host and switch events')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--output-dir', required=True, help='directory for per-stage flow tables and interface snapshots')
    parser.add_argument('--controller-port', default=6633, type=int, help='port of the running local Floodlight controller')
    options = parser.parse_args()
    setLogLevel('warning')
    verify(os.path.abspath(options.output_dir), options.controller_port)
