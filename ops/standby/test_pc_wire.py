"""A/B the PC capture protocol in disposable PG17 labs against the #290 baseline."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
from pathlib import Path
import secrets
import socket
from statistics import median
import sys
import tempfile
from threading import Event
from types import ModuleType

import psycopg

import cipher_sync
import cloud_lab
import pg_meter
import sync_lab
import test_cloud_rows


BASELINE = '2de09199e2e36873644bb6bd169b91601f39a8c39500702254ea4e8249c8d745'


def previous(path):
    # Only execute the exact checked-in #290 implementation. Normalize CRLF.
    code = path.read_text(encoding='utf-8')
    if hashlib.sha256(code.encode()).hexdigest() != BASELINE:
        raise ValueError('need #290 cipher_sync.py')
    module = ModuleType('pc_before')
    exec(compile(code, 'pc_before', 'exec'), vars(module))
    return module


@contextmanager
def measured(admin, client, database, role):
    port = pg_meter._port(admin, client, database)
    stop = Event()
    with socket.socket() as listener, ThreadPoolExecutor(max_workers=1) as workers:
        listener.bind(('127.0.0.1', 0))
        listener.listen(1)
        listener.settimeout(.25)
        result = workers.submit(pg_meter._relay, listener, port, stop)
        receipt = {}
        try:
            with psycopg.connect(host='127.0.0.1', hostaddr='127.0.0.1', port=listener.getsockname()[1],
                                 dbname=database, user=role, password=client['password'], autocommit=True,
                                 sslmode='disable', gssencmode='disable', require_auth='scram-sha-256',
                                 connect_timeout=5) as db:
                yield db, receipt
            receipt['bytes'] = result.result(timeout=10)
        finally:
            stop.set()


def compare(a, b, old):
    a.execute('GRANT SELECT ON ALL TABLES IN SCHEMA shareroom_pilot TO sr_archive')
    a.execute('GRANT SELECT ON ALL SEQUENCES IN SCHEMA shareroom_pilot TO sr_archive')
    arc = cloud_lab._client(a, 'sr_archive')
    standby = cloud_lab._client(b, 'sr_cipher_sync')
    target, _, _ = test_cloud_rows._seed(a)
    key = secrets.token_bytes(32)

    def cycle(version, pin, expected):
        with measured(a, arc, 'cloud_a', 'sr_archive') as (src, left), \
                measured(b, standby, 'offline_trial', 'sr_cipher_sync') as (dest, right):
            report = version.capture(src, dest, key, pin, 1048576)
        assert report['changed'] == expected and report['head'] != pin
        return report['head'], dict(source=left['bytes'], standby=right['bytes'],
                                    total=left['bytes'] + right['bytes'], copy=report['clearBytes'])

    def cross_read(version, pin):
        with measured(b, standby, 'offline_trial', 'sr_cipher_sync') as (db, _):
            meta, tables = version.retrieve(db, key, pin)
        with cipher_sync.transaction(a, read=True):
            assert len(tables) == 117 and meta['data'] == cipher_sync.fingerprint(a)
            assert meta['seq'] == cipher_sync.sequences(a)

    pin, _ = cycle(old, None, 117)
    output = dict(synthetic=True, pg=a.info.server_version, baseline=BASELINE)
    for scenario, changed in [('idle', 0), ('oneEdit', 1)]:
        before, after = [], []
        for index in range(3):
            if changed:
                assert a.execute('UPDATE shareroom_pilot.personal_tasks SET title=%s WHERE id=%s',
                                 ('task-edit-' + str(index), target)).rowcount == 1
            # Both clients see the very same snapshot and starting ciphertext.
            # Only the two possible mutations are reset inside this disposable lab.
            start = b.execute("""SELECT payload,name FROM sr_cipher.parts
                                 WHERE name IN ('_head','personal_tasks')""", binary=True).fetchall()
            assert len(start) == 2
            old_pin, first = cycle(old, pin, changed)
            cross_read(cipher_sync, old_pin)
            with b.transaction(), b.cursor() as cur:
                cur.executemany('UPDATE sr_cipher.parts SET payload=%s WHERE name=%s', start)
            pin, second = cycle(cipher_sync, pin, changed)
            cross_read(old, pin)
            assert first['copy'] == second['copy'] and second['total'] < first['total']
            before.append(first)
            after.append(second)
        savings = median(x['total'] - y['total'] for x, y in zip(before, after))
        output[scenario] = dict(before=before, after=after, medianSavedBytes=savings)
    output.update(crossReads=12, idleSaved31Days=output['idle']['medianSavedBytes'] * 720 * 31)
    return output


if __name__ == '__main__':
    if not __debug__:
        raise RuntimeError('enable assertions')
    baseline = previous(Path(sys.argv[2]))
    with tempfile.TemporaryDirectory() as tmp, sync_lab._without_pg_env(), \
            cloud_lab.lab(Path(sys.argv[1]), Path(tmp), version=48) as (source, dest, _):
        print(json.dumps(compare(source, dest, baseline)))
