"""Count PostgreSQL response payload bytes in the two disposable PG17 labs.

Include authentication, protocol framing and query responses. Exclude client
requests, TCP/IP headers, TLS (disabled in this lab) and the direct admin probes.
No payload decoding, recording or logging. One connection per test client.
"""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from select import select
import socket
from threading import Event


_HOST = '127.0.0.1'


def _port(db, client, database):
    info = db.info
    if not (info.host == info.hostaddr == _HOST and info.port == client['port']
            and info.dbname == client['database'] == database and info.server_version // 10000 == 17
            and db.execute("""
                SELECT current_setting('cluster_name') ~ '^sr_lab_[0-9a-f]{24}$'
                   AND inet_server_addr()=inet '127.0.0.1' AND inet_server_port()=%s
                   AND current_setting('listen_addresses')='127.0.0.1'
            """, (info.port,)).fetchone() == (True,)):
        raise ValueError('meter requires sync_lab')
    return info.port


def _relay(listener, port, stopped):
    while not stopped.is_set():
        try:
            client, _ = listener.accept()
            break
        except socket.timeout:
            continue
    else:
        return 0
    listener.close()
    with client, socket.create_connection((_HOST, port), timeout=5) as server:
        for stream in (client, server):
            stream.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            stream.settimeout(5)
        total = 0
        buffer = bytearray(65536)
        try:
            while not stopped.is_set():
                ready, _, _ = select([client, server], [], [], 0.25)
                for incoming in ready:
                    count = incoming.recv_into(buffer)
                    if not count:
                        return total
                    outgoing = client if incoming is server else server
                    outgoing.sendall(memoryview(buffer)[:count])
                    if incoming is server:
                        total += count
        finally:
            buffer[:] = bytes(len(buffer))
        return total


@contextmanager
def measure(a, b, request, enabled):
    """Yield a shallow request copy and a receipt populated on clean exit."""
    if not enabled:
        yield request, None
        return
    source = _port(a, request['source'], 'cloud_a')
    dest = _port(b, request['target'], 'offline_trial')
    if source == dest:
        raise ValueError('meter requires separate labs')
    used = 'SELECT used FROM sr_cloud.state WHERE id=1'
    before = b.execute(used).fetchone()[0]
    receipt = {}
    routed = request.copy()
    stopped = Event()
    with socket.socket() as left, socket.socket() as right, ThreadPoolExecutor(max_workers=2) as workers:
        for side, listener in [('source', left), ('target', right)]:
            listener.bind((_HOST, 0))
            listener.listen(1)
            listener.settimeout(0.25)
            routed[side] = dict(request[side], port=listener.getsockname()[1])
        responses = [workers.submit(_relay, sock, port, stopped)
                     for sock, port in ((left, source), (right, dest))]
        try:
            yield routed, receipt
        finally:
            stopped.set()
        first, second = (response.result() for response in responses)
    receipt.update(sourceBytes=first, destBytes=second, totalBytes=first + second,
                   chargedBytes=b.execute(used).fetchone()[0] - before)
