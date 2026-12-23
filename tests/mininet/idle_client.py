import http.client
import sys
import time

connection = http.client.HTTPConnection(sys.argv[1], 80, timeout=6)
def request():
    connection.request('GET', '/')
    return connection.getresponse().read().decode().strip()

first = request()
port = connection.sock.getsockname()[1]
second = request()
assert first == second and port == connection.sock.getsockname()[1]
print(f'Persistent TCP connection, client port {port}: {first}, {second}.', flush=True)
print('Idling for 26 seconds, then reusing the open connection ...', flush=True)
time.sleep(26)
try:
    answer = request()
except ConnectionResetError:
    print('Client observed ECONNRESET after idle flow expiration.', flush=True)
else:
    raise RuntimeError(f'Expected ECONNRESET after expiration; got {answer}')
