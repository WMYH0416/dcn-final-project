"""Check ECMP and broadcast through a diamond link failure against a running routing controller."""
from __future__ import print_function
import argparse
from functools import partial
import glob
import os
import re
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import time
import uuid

HTTP_PORT = 45861
BROADCAST_PORT = 45862
HOSTS = ('h1', 'h2', 'h3', 'h4')
CLOCK = getattr(time, 'monotonic', time.time)


def log(message):
    print(message)
    sys.stdout.flush()


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def stop(proc, sig=signal.SIGTERM):
    if proc.poll() is None:
        proc.send_signal(sig)
        until = CLOCK() + 3
        while proc.poll() is None and CLOCK() < until:
            time.sleep(.05)
        if proc.poll() is None:
            proc.kill()
    proc.wait()


def until(probe, description, timeout=45):
    deadline = CLOCK() + timeout
    while CLOCK() < deadline:
        result = probe()
        if result:
            return result
        time.sleep(.3)
    raise RuntimeError('Timed out waiting for ' + description)


def run(command):
    return subprocess.check_output(command, stderr=subprocess.STDOUT).decode('utf-8', 'replace')


def ofctl(command):
    return run(['ovs-ofctl', '-O', 'OpenFlow13', command, 's1'])


def snapshot(root, filename, command):
    with open(os.path.join(root, filename), 'w') as output:
        try:
            output.write(ofctl(command))
        except subprocess.CalledProcessError as e:
            output.write(e.output.decode('utf-8', 'replace'))


def route_to_h4():
    base = []
    split = {}
    for row in ofctl('dump-flows').splitlines():
        if 'dl_dst=00:00:00:00:00:04' not in row or 'actions=' not in row:
            continue
        actions = row.split('actions=', 1)[1]
        group = re.match(r'group:(\d+)', actions)
        if group:
            gid = group.group(1)
            for desc in ofctl('dump-groups').splitlines():
                if re.search(r'\bgroup_id=' + gid + r'\b', desc) and 'type=select' in desc:
                    return 'SELECT', gid, [int(p) for p in re.findall(r'output:(\d+)', desc)], {}
        output = re.match(r'output:(\d+)\s*$', actions)
        if not output:
            continue
        port = int(output.group(1))
        if re.search(r'\bip\b', row):
            base.append(port)
        if re.search(r'\btcp\b', row):
            match = re.search(r'\b(?:tp_src|tcp_src)=(0x[0-9a-f]+|\d+)/(0x[0-9a-f]+|\d+)\b', row, re.I)
            if match and int(match.group(2), 0) == 1:
                split[int(match.group(1), 0) & 1] = port
    if len(base) == 1 and sorted(split) == [0, 1] and base[0] in split.values():
        return 'TCP source parity', None, sorted(set(split.values())), split
    if len(base) == 1 and not split:
        return 'direct', None, base, {}
    return 'incomplete', None, [], {}


def bucket_counts(gid):
    if gid is None:
        return []
    try:
        stats = ofctl('dump-group-stats')
    except subprocess.CalledProcessError:
        return []
    for row in stats.splitlines():
        if re.search(r'\bgroup_id=' + gid + r'\b', row):
            counts = [int(n) for n in re.findall(r'bucket\d+:packet_count=(\d+)', row)]
            return counts if all(n < 2**64 - 1 for n in counts) else []
    return []


def wait_route(net, ports):
    last_announcement = [0]
    def expected():
        if CLOCK() - last_announcement[0] > 4:
            last_announcement[0] = CLOCK()
            for h in net.hosts:
                h.cmd('arping -q -U -c 1 -I %s %s' % (h.defaultIntf().name, h.IP()))
        state = route_to_h4()
        if sorted(state[2]) == ports and (state[0] == 'direct') == (len(ports) == 1):
            return state
    return until(expected, 'route with next-hop ports %s' % ports, 65)


def ping_pairs(net):
    missing = []
    for src in net.hosts:
        for dst in net.hosts:
            if src == dst:
                continue
            reply = src.cmd('env LC_ALL=C ping -n -c 1 -W 1 ' + dst.IP())
            if not re.search(r'\b1 (?:packets? )?received\b', reply):
                missing.append('%s->%s %s' % (src.name, dst.name, reply.strip().split('\n')[-1]))
    if missing:
        log('  ICMP pairs awaiting convergence: %s' % ', '.join(missing))
    return '12/12' if not missing else False


def serve(root):
    try:
        from http.server import HTTPServer, SimpleHTTPRequestHandler
    except ImportError:
        from BaseHTTPServer import HTTPServer
        from SimpleHTTPServer import SimpleHTTPRequestHandler
    os.chdir(root)
    HTTPServer(('', HTTP_PORT), SimpleHTTPRequestHandler).serve_forever()


def listen_broadcast(ready, token):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.bind(('', BROADCAST_PORT))
    sock.settimeout(.2)
    with open(ready, 'w'):
        pass
    total = 0
    deadline = CLOCK() + 4
    while CLOCK() < deadline:
        try:
            data, _ = sock.recvfrom(1024)
        except socket.timeout:
            continue
        if data == token.encode('ascii'):
            total += 1
    sock.close()
    print(total)


def send_broadcast(token):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    sock.sendto(token.encode('ascii'), ('10.255.255.255', BROADCAST_PORT))
    sock.close()


def broadcast(net, source, root):
    script = os.path.abspath(__file__)
    token = uuid.uuid4().hex
    listeners = []
    try:
        for name in HOSTS:
            if name == source:
                continue
            ready = os.path.join(root, token + name)
            proc = net.get(name).popen([sys.executable, script, 'receive', ready, token], stdout=subprocess.PIPE)
            listeners.append((name, proc, ready))
        until(lambda: all(os.path.exists(r) for _, _, r in listeners), 'broadcast listeners', 3)
        sender = net.get(source).popen([sys.executable, script, 'send', token])
        try:
            check(sender.wait() == 0, 'Broadcast sender failed')
        finally:
            stop(sender)
        counts = {}
        for name, proc, _ in listeners:
            out = proc.communicate()[0]
            check(proc.returncode == 0, 'Broadcast listener failed: ' + name)
            counts[name] = int(out.strip())
        log('  one broadcast from %s; copies %s' % (source, sorted(counts.items())))
        check(all(n == 1 for n in counts.values()), 'Missing or duplicate broadcast')
    finally:
        for _, proc, _ in listeners:
            stop(proc)


def tcp_trials(net, root, stage, gid, ports, split, token, number):
    # Match only test SYNs in the h1 -> h4 direction. LLDP, ARP and ACKs cannot inflate either branch.
    capture_filter = ('tcp and src host 10.0.0.1 and dst host 10.0.0.4 and dst port %d '
                      'and (tcp[13] & 0x12 = 0x02)' % HTTP_PORT)
    captures = []
    try:
        for port in ports:
            prefix = os.path.join(root, '%s-port%d' % (stage, port))
            with open(prefix + '.err', 'w') as err:
                proc = subprocess.Popen(['tcpdump', '-nn', '-U', '-s', '96', '-i', 's1-eth%d' % port,
                                         '-w', prefix + '.pcap', capture_filter], stderr=err)
            captures.append((port, prefix, proc))
        def ready():
            for port, prefix, proc in captures:
                with open(prefix + '.err') as err:
                    message = err.read()
                check(proc.poll() is None, 'tcpdump port %d: %s' % (port, message))
                if 'listening on' not in message:
                    return False
            return True
        until(ready, 'branch captures', 5)
        before = bucket_counts(gid)
        first = {'initial': 20000, 'cut': 21000, 'restored': 22000}[stage]
        local_ports = set(range(first, first + number))
        for local_port in sorted(local_ports):
            response = net.get('h1').cmd("curl --noproxy '*' --local-port %d -fsS --max-time 4 http://10.0.0.4:%d/probe" % (local_port, HTTP_PORT))
            check(response.strip() == token, 'HTTP on source port %d: %s' % (local_port, response))
        time.sleep(1.5)  # Allow libpcap to deliver its last kernel buffer before SIGINT.
        after = bucket_counts(gid)
        branch = {}
        distinct = {}
        for port, prefix, proc in captures:
            stop(proc, signal.SIGINT)
            with open(prefix + '.err') as err:
                msg = err.read()
            check(re.search(r'\b0 packets? dropped by kernel', msg), 'Incomplete capture: ' + msg)
            trace = subprocess.check_output(['tcpdump', '-nn', '-r', prefix + '.pcap'], stderr=subprocess.PIPE)
            trace = trace.decode('ascii', 'replace')
            sources = [int(i) for i in re.findall(r'10\.0\.0\.1\.(\d+) > 10\.0\.0\.4\.', trace)]
            branch[port] = len(sources)
            distinct[port] = set(sources)
        log('  %d/%d independent HTTP connections; matching TCP SYNs by physical egress %s' %
            (number, number, sorted(branch.items())))
        log('  distinct connections by physical egress %s; source ports %d-%d' %
            (sorted((p, len(s)) for p, s in distinct.items()), first, first + number - 1))
        if before and len(before) == len(after) == len(ports):
            deltas = [b-a for a,b in zip(before, after)]
            log('  SELECT bucket packet-counter increments: %s' % deltas)
            if min(deltas) <= 0:
                log('  Inactive or reset bucket counter; physical egress capture is authoritative.')
        elif gid:
            log('  Switch did not report usable bucket counters; branch capture used.')
        check(min(branch.values()) > 0 and sum(branch.values()) >= number,
              'Captured SYNs did not demonstrate coverage of the selected branches')
        check(set.union(*distinct.values()) == local_ports and sum(len(s) for s in distinct.values()) == number,
              'Captured connection identities were missing or duplicated across branches')
        if split:
            check(all(split[i & 1] == p for p, sources in distinct.items() for i in sources),
                  'Observed physical egress disagrees with TCP source-port rule')
            log('  all observed connection egresses matched TCP source parity %s' % sorted(split.items()))
    finally:
        for _, _, proc in captures:
            stop(proc, signal.SIGINT)


def experiment(port, number, evidence):
    from mininet.log import setLogLevel
    from mininet.net import Mininet
    from mininet.node import OVSSwitch, RemoteController
    from mininet.topo import Topo
    setLogLevel('warning')
    bridges = run(['ovs-vsctl', 'list-br']).splitlines()
    check(not (set(bridges) & set(['s1','s2','s3','s4'])), 'Diamond bridge already exists')
    if evidence and not os.path.isdir(evidence):
        os.makedirs(evidence)
    topo = Topo()
    for i in range(1, 5):
        topo.addLink(topo.addHost('h%d' % i), topo.addSwitch('s%d' % i), port2=1)
    for a, ap, b, bp in [(1,2,2,2),(1,3,3,2),(2,3,4,2),(3,3,4,3)]:
        topo.addLink('s%d'%a, 's%d'%b, port1=ap, port2=bp)
    root = tempfile.mkdtemp(prefix='dcn-diamond-')
    net = None
    server = None
    try:
        token = uuid.uuid4().hex
        with open(os.path.join(root, 'probe'), 'w') as f:
            f.write(token)
        net = Mininet(topo=topo, build=False, autoSetMacs=True, controller=None,
                      switch=partial(OVSSwitch, protocols='OpenFlow13', failMode='secure'))
        net.addController('c0', controller=RemoteController, ip='127.0.0.1', port=port)
        net.build()
        net.start()
        with open(os.path.join(root,'http.log'),'w') as out:
            server = net.get('h4').popen([sys.executable, os.path.abspath(__file__), 'serve', root], stderr=out)
        def listening():
            check(server.poll() is None, 'HTTP server exited')
            return re.search(r':%04X\s+\S+\s+0A\b' % HTTP_PORT, net.get('h4').cmd('cat /proc/net/tcp'))
        until(listening, 'HTTP server', 8)
        for stage, ports, source in [('initial', [2,3], 'h1'), ('cut', [3], 'h2'), ('restored', [2,3], 'h4')]:
            if stage != 'initial':
                net.configLinkStatus('s1', 's2', 'down' if stage == 'cut' else 'up')
            mode, gid, actual, split = wait_route(net, ports)
            log('%s: s1 -> h4 ports %s / %s' % (stage, actual, mode + (' group ' + gid if gid else '')))
            snapshot(root, stage + '.flows', 'dump-flows')
            snapshot(root, stage + '.groups', 'dump-groups')
            log('  ordered ICMP host pairs: ' + until(lambda: ping_pairs(net), 'all 12 ordered pairs'))
            snapshot(root, stage + '-before.stats', 'dump-group-stats')
            tcp_trials(net, root, stage, gid, actual, split, token, number)
            snapshot(root, stage + '-after.stats', 'dump-group-stats')
            broadcast(net, source, root)
    finally:
        if server is not None:
            stop(server)
        try:
            if net is not None:
                net.stop()
        finally:
            if evidence:
                for ext in ('flows', 'groups', 'stats', 'pcap', 'err'):
                    for name in glob.glob(os.path.join(root, '*.' + ext)):
                        shutil.copy(name, evidence)
            shutil.rmtree(root)


if __name__ == '__main__':
    if sys.argv[1:2] == ['serve']:
        serve(sys.argv[2])
    elif sys.argv[1:2] == ['receive']:
        listen_broadcast(sys.argv[2], sys.argv[3])
    elif sys.argv[1:2] == ['send']:
        send_broadcast(sys.argv[2])
    else:
        parser = argparse.ArgumentParser(description=__doc__)
        parser.add_argument('--controller-port', type=int, default=6633)
        parser.add_argument('--connections', type=int, default=32)
        parser.add_argument('--output-dir', help='keep switch snapshots and branch captures')
        args = parser.parse_args()
        if not 2 <= args.connections <= 256:
            parser.error('--connections must be between 2 and 256')
        try:
            experiment(args.controller_port, args.connections, args.output_dir)
        except (RuntimeError, OSError, subprocess.CalledProcessError) as e:
            log('FAIL: ' + str(e))
            sys.exit(1)
        log('PASS')
