"""Run under sudo in the guest after starting Floodlight with loadbalancer.prop."""
from __future__ import print_function

import argparse
import json
import os
import re
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from contextlib import closing

try:
    from http.client import HTTPConnection
    from http.server import BaseHTTPRequestHandler, HTTPServer
    from socketserver import ThreadingMixIn
except ImportError:  # The course appliance uses Python 2.7.
    from httplib import HTTPConnection
    from BaseHTTPServer import BaseHTTPRequestHandler, HTTPServer
    from SocketServer import ThreadingMixIn


VIP = '10.0.100.1'
VIRTUAL_MAC = '00:00:01:00:00:01'
SOURCE_PORT = 41000
INGRESS = {'h1': 's1', 'h4': 's4'}
BACKENDS = {'h2': '10.0.0.2', 'h3': '10.0.0.3'}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def wait_for(predicate, label, timeout=40):
    end = time.time() + timeout
    while time.time() < end:
        if predicate():
            return
        time.sleep(0.1)
    raise RuntimeError('Timed out waiting for ' + label)


def save_json(path, value):
    temp = path + '.new'
    with open(temp, 'w') as stream:
        json.dump(value, stream, indent=2, sort_keys=True)
        stream.write('\n')
    os.rename(temp, path)


def read_json(path):
    with open(path) as stream:
        return json.load(stream)


def serve(name, ready):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = 'HTTP/1.1'

        def do_GET(self):
            body = json.dumps({'backend': name, 'client': self.client_address}).encode('ascii')
            self.send_response(200)
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    class Server(ThreadingMixIn, HTTPServer):
        daemon_threads = True

    server = Server(('0.0.0.0', 80), Handler)
    try:
        save_json(ready, True)
        server.serve_forever()
    finally:
        server.server_close()


def client(name, address, sync):
    def marker(phase):
        return os.path.join(sync, name + '-' + phase)

    with closing(socket.socket(socket.AF_INET, socket.SOCK_STREAM)) as sock:
        sock.settimeout(12)
        sock.bind((address, SOURCE_PORT))
        save_json(marker('ready'), True)
        wait_for(lambda: os.path.exists(os.path.join(sync, 'start')), 'coordinated start')
        sock.connect((VIP, 80))
        connection = HTTPConnection(VIP, timeout=12)
        connection.sock = sock
        record = {'local': sock.getsockname(), 'peer': sock.getpeername(), 'responses': []}
        for phase in ('first', 'second'):
            if phase == 'second':
                wait_for(lambda: os.path.exists(os.path.join(sync, 'continue')), 'both open connections')
            require(connection.sock is sock, name + ' lost its original HTTP connection')
            connection.request('GET', '/' + phase)
            response = connection.getresponse()
            require(response.status == 200, name + ' HTTP status ' + str(response.status))
            record['responses'].append(json.loads(response.read().decode('ascii')))
            save_json(marker(phase), record)


def command(args):
    return subprocess.check_output(args, stderr=subprocess.STDOUT).decode('utf-8', 'replace')


def flows(switch):
    return command(['ovs-ofctl', '-O', 'OpenFlow13', 'dump-flows', switch])


def translation(line, side, mac, address):
    # OVS releases print either the OXM set_field syntax or its modify alias.
    mac_actions = ['set_field:%s->eth_%s' % (mac, side), 'mod_dl_%s:%s' % (side, mac)]
    ip_actions = ['set_field:%s->%s_%s' % (address, field, side) for field in ('ip', 'ipv4')]
    ip_actions.append('mod_nw_%s:%s' % (side, address))
    return any(action in line for action in mac_actions) and any(action in line for action in ip_actions)


def check_rule(rows, client_ip, backend, backend_mac, reverse):
    if reverse:
        src, dst, sport, dport = backend, client_ip, 80, SOURCE_PORT
        side, mac, address = 'src', VIRTUAL_MAC, VIP
    else:
        src, dst, sport, dport = client_ip, VIP, SOURCE_PORT, 80
        side, mac, address = 'dst', backend_mac, backend
    required = {'table=0', 'tcp', 'nw_src=' + src, 'nw_dst=' + dst,
                'tp_src=' + str(sport), 'tp_dst=' + str(dport), 'idle_timeout=20'}
    for row in rows:
        if 'actions=' not in row:
            continue
        fields, actions = row.lower().split('actions=', 1)
        # OVS "tcp" is shorthand for Ethernet IPv4 + IP protocol TCP.
        tokens = set(re.split(r'[,\s]+', fields))
        if required.issubset(tokens) and 'goto_table:1' in actions and translation(actions, side, mac, address):
            return row.strip()
    raise RuntimeError('Missing %s rule with the six-field match and translation %s -> %s' %
                       (side, src, dst))


def network(port):
    from mininet.log import setLogLevel
    from mininet.net import Mininet
    from mininet.node import OVSSwitch, RemoteController
    from mininet.topo import Topo

    setLogLevel('warning')
    topo = Topo()
    for i in range(1, 5):
        sw = topo.addSwitch('s%d' % i, protocols='OpenFlow13', failMode='secure')
        host = topo.addHost('h%d' % i, ip='10.0.0.%d/8' % i, mac='00:00:00:00:00:%02x' % i)
        topo.addLink(host, sw)
        if i > 1:
            topo.addLink('s%d' % (i - 1), sw)
    net = Mininet(topo=topo, controller=None, switch=OVSSwitch)
    net.addController('c0', controller=RemoteController, ip='127.0.0.1', port=port)
    return net


def trial(port, out, result):
    for bridge in command(['ovs-vsctl', 'list-br']).splitlines():
        require(bridge not in ('s1', 's2', 's3', 's4'), 'Existing test bridge ' + bridge)
    net = network(port)
    sync = tempfile.mkdtemp(prefix='dcn-dual-')
    workers, logs = {}, []

    def start(host, arguments):
        name = host.name
        log = open(os.path.join(out, name + '.log'), 'w')
        logs.append(log)
        worker = host.popen([sys.executable, '-u', os.path.realpath(__file__)] + arguments,
                            stdout=log, stderr=subprocess.STDOUT)
        workers[name] = worker

    def all_marked(names, phase):
        for name in names:
            if not os.path.isfile(os.path.join(sync, name + '-' + phase)):
                require(workers[name].poll() is None, '%s exited; see %s.log' % (name, name))
                return False
        return True

    try:
        net.start()
        wait_for(lambda: all('nw_dst=' + VIP in flows(s) for s in INGRESS.values()), 'VIP rules')
        for host in net.hosts:
            host.cmd('arping -q -c 2 -U -I %s %s' % (host.defaultIntf().name, host.IP()))

        def routes_ready():
            for switch in INGRESS.values():
                routes = [line for line in flows(switch).splitlines() if 'table=1' in line]
                if not all(any('dl_dst=' + h.MAC() in line for line in routes) for h in net.hosts):
                    return False
            return True

        wait_for(routes_ready, 'all four host routes on both ingress switches', 65)
        for name in BACKENDS:
            start(net.get(name), ['_server', name, os.path.join(sync, name + '-ready')])
        wait_for(lambda: all_marked(BACKENDS, 'ready'), 'backend HTTP listeners')
        for name in INGRESS:
            start(net.get(name), ['_client', name, net.get(name).IP(), sync])
        wait_for(lambda: all_marked(INGRESS, 'ready'), 'both clients bound to port 41000')
        save_json(os.path.join(sync, 'start'), True)
        wait_for(lambda: all_marked(INGRESS, 'first'), 'both first HTTP responses')
        save_json(os.path.join(sync, 'continue'), True)
        wait_for(lambda: all_marked(INGRESS, 'second'), 'both second HTTP responses')
        for name, switch in sorted(INGRESS.items()):
            host = net.get(name)
            record = read_json(os.path.join(sync, name + '-second'))
            result['clients'][name] = record
            backend = record['responses'][0]['backend']
            require(backend in BACKENDS, name + ' unexpected backend ' + backend)
            require(record['peer'] == [VIP, 80] and record['local'] == [host.IP(), SOURCE_PORT],
                    name + ' TCP endpoints incorrect')
            require(all(r == {'backend': backend, 'client': [host.IP(), SOURCE_PORT]}
                        for r in record['responses']), name + ' connection binding changed')
            record['neighbor'] = host.cmd('ip neigh show ' + VIP).strip()
            require(VIRTUAL_MAC in record['neighbor'].lower(), name + ' virtual MAC missing')
            snapshot = flows(switch)
            with open(os.path.join(out, switch + '.flows'), 'w') as stream:
                stream.write(snapshot)
            record['ingress'] = switch
            record['rules'] = [check_rule(snapshot.splitlines(), host.IP(), BACKENDS[backend],
                                          net.get(backend).MAC(), reverse) for reverse in (False, True)]
            print('%s via %s | %s:%d -> %s:80 | %s twice | two directional rules' %
                  (name, switch, host.IP(), SOURCE_PORT, VIP, backend))
        require(set(r['responses'][0]['backend'] for r in result['clients'].values()) == set(BACKENDS),
                'Two simultaneous new connections did not select different backends')
    finally:
        try:
            for worker in workers.values():
                if worker.poll() is None:
                    worker.terminate()
            for worker in workers.values():
                worker.wait()
        finally:
            for log in logs:
                log.close()
            try:
                net.stop()
            finally:
                shutil.rmtree(sync)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--port', type=int, default=6633, help='local Floodlight OpenFlow port')
    parser.add_argument('--output-dir', required=True, help='directory for summary.json, flow dumps and host logs')
    args = parser.parse_args()
    out = os.path.abspath(args.output_dir)
    if not os.path.isdir(out):
        os.makedirs(out)
    result = {'vip': VIP, 'source_port': SOURCE_PORT, 'clients': {}, 'status': 'FAIL'}
    try:
        trial(args.port, out, result)
        result['status'] = 'PASS'
        print('PASS: both overlapping connections used separate ingress switches and distinct backends.')
    except Exception as error:
        result['error'] = str(error)
        print('FAIL: ' + str(error), file=sys.stderr)
    finally:
        save_json(os.path.join(out, 'summary.json'), result)
    return int(result['status'] != 'PASS')


if __name__ == '__main__':
    if sys.argv[1:2] == ['_server']:
        serve(*sys.argv[2:])
    elif sys.argv[1:2] == ['_client']:
        client(*sys.argv[2:])
    else:
        sys.exit(main())
