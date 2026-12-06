"""Loopback prototypes for issue 68. No network or database outside this process."""
from contextlib import closing
import http.client

import os
import sqlite3

import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path
from tempfile import TemporaryDirectory

SAMPLES = 40
DELAY_MS = 10


def percentile(values):
    return sorted(values)[(len(values) * 95 + 99) // 100 - 1]


def measure(mode, folder):
    lock = threading.Lock()
    condition = threading.Condition(lock)
    received = {}
    deliveries = 0
    offset = 0
    stop = threading.Event()
    log = folder / "events.log"
    log.touch()
    database = folder / "queue.sqlite"
    with closing(sqlite3.connect(database, isolation_level=None)) as db:
        db.execute("create table queue (id text primary key)")

    class Ingress(BaseHTTPRequestHandler):
        def do_POST(self):
            key = self.rfile.read(int(self.headers["Content-Length"])).decode()
            if mode == "log":
                with log.open("a", encoding="ascii") as fp:
                    fp.write(key + "\n")
                    fp.flush()
                    os.fsync(fp.fileno())
            elif mode == "queue":
                with closing(sqlite3.connect(database, isolation_level=None)) as db:
                    db.execute("insert or ignore into queue values (?)", (key,))
            else:
                (folder / (key + ".pending")).touch(exist_ok=True)
            self.send_response(202)
            self.end_headers()

        def log_message(self, *args):
            pass

    def collect():
        nonlocal offset, deliveries
        while not stop.wait(0.001):
            if mode == "log":
                with log.open(encoding="ascii") as fp:
                    fp.seek(offset)
                    # Protect against observing a partial last line during append.
                    lines = fp.read().splitlines(keepends=True)
                    keys = [s.rstrip("\n") for s in lines if s.endswith("\n")]
                    offset += sum(len(k) + len(os.linesep) for k in keys)
            elif mode == "queue":
                with closing(sqlite3.connect(database, isolation_level=None)) as db:
                    keys = [row[0] for row in db.execute("select id from queue order by rowid limit 40")]
            else:
                keys = [p.stem for p in folder.glob("*.pending")]
            for key in keys:
                time.sleep(DELAY_MS / 1000)
                with condition:
                    deliveries += 1
                    received.setdefault(key, time.perf_counter())
                    condition.notify_all()
                if mode == "queue":
                    with closing(sqlite3.connect(database, isolation_level=None)) as db:
                        db.execute("delete from queue where id=?", (key,))
                elif mode == "spool":
                    (folder / (key + ".pending")).unlink(missing_ok=True)

    def request(port, key):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=5)
        try:
            conn.request("POST", "/", body=key)
            response = conn.getresponse()
            response.read()
            assert response.status == 202
        finally:
            conn.close()

    with HTTPServer(("127.0.0.1", 0), Ingress) as server:
        server_thread = threading.Thread(target=server.serve_forever)
        worker = threading.Thread(target=collect)
        server_thread.start()
        worker.start()
        try:
            start, latency = {}, []
            for n in range(SAMPLES):
                key = str(uuid.uuid5(uuid.NAMESPACE_URL, "meeting-failure/" + str(n)))
                start[key] = time.perf_counter()
                request(server.server_port, key)
                latency.append(1000 * (time.perf_counter() - start[key]))
                if n % 10 == 0:
                    request(server.server_port, key)
            with condition:
                if not condition.wait_for(lambda: len(received) == SAMPLES, timeout=20):
                    raise RuntimeError("missing receipts")
                delays = [1000 * (received[key] - sent) for key, sent in start.items()]
            print(f"{mode} tracked={len(received)}/{SAMPLES} redeliveries_at_last_receipt={deliveries-SAMPLES} "
                  f"http_p95_ms={percentile(latency):.3f} detection_p95_ms={percentile(delays):.3f}")
        finally:
            stop.set()
            worker.join()
            server.shutdown()
            server_thread.join()


if __name__ == "__main__":
    for mode in ("log", "queue", "spool"):
        for _ in range(3):
            with TemporaryDirectory() as tmp:
                measure(mode, Path(tmp))
