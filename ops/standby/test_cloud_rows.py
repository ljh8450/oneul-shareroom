"""Exercise V2 -> V3 on a real V49 table in disposable, metered PG17 labs."""
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
import time

import archive
import cipher_sync
import cloud_lab
import cloud_restore
import pg_meter


TABLE = 'personal_tasks'
LAB_ENV = {'PATH', 'SYSTEMROOT', 'WINDIR', 'DENO_DIR', 'TMP', 'TEMP', 'HOME',
           'USERPROFILE', 'LOCALAPPDATA', 'APPDATA'}


def _check(condition, step):
    if not condition:
        raise AssertionError('cloud rows: ' + step)


def _seed(a):
    # Deterministic, varied content plus COPY escapes. Keep every edited row
    # under 1 KiB while the full table exceeds 100 KiB even before framing.
    a.execute("""
        INSERT INTO shareroom_pilot.personal_tasks(id,owner_id,title,memo,created_at)
        SELECT lpad(to_hex(n),32,'0')::uuid, '00000000-0000-4000-8000-000000000001',
               'task-'||n, repeat('한글',5)||chr(9)||chr(10)||chr(92)||'N'||
                 (SELECT string_agg(encode(sha256(convert_to(n||':'||s,'UTF8')),'hex'),'' ORDER BY s)
                    FROM generate_series(1,8) g(s)),
               timestamptz '2026-01-01 00:00:00+00'
        FROM generate_series(1,224) tasks(n)
    """)
    # Target a populated bucket. Deletion must leave its peers untouched.
    return a.execute("""
        WITH tasks AS (
            SELECT id,title,get_byte(sha256(record_send(r)),0)%32 slot
            FROM shareroom_pilot.personal_tasks r WHERE memo IS NOT NULL
        )
        SELECT id,title,slot FROM tasks
        WHERE slot IN (SELECT slot FROM tasks GROUP BY slot HAVING count(*)>=4)
        ORDER BY id LIMIT 1
    """).fetchone()


def _check_receipt(a, b, keys, version, since):
    meta, rows = cloud_restore.read_cloud(b, keys, since)
    _check(meta['v'] == version, 'version')
    with cipher_sync.transaction(a, read=True):
        _check(meta['data'] == cipher_sync.fingerprint(a)
               and meta['shape'] == cipher_sync.catalog(a, keys['schema'])
               and meta['seq'] == cipher_sync.sequences(a), 'source facts')
        with a.cursor().copy('COPY shareroom_pilot.personal_tasks TO STDOUT') as stream:
            source = b''.join(stream)
    # COPY backslash-escapes newlines. Sorting ignores changed physical order
    # but still counts duplicates and checks the terminal newline.
    _check(sorted(source.split(b'\n')) == sorted(rows[TABLE].split(b'\n')), 'row content')
    if version == 3:
        slots = meta['rows'][TABLE]
        _check(len(slots) == 32 and sum(s[1] for s in slots if s) == len(source), 'bucket sizes')
    return meta, rows


def exercise(binaries, deno, parent, service=None):
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        keys = dict(encryption=secrets.token_hex(32), pin=secrets.token_hex(32), schema=cfg['schema'])
        with cipher_sync.transaction(a, read=True):
            keys.update(shape=cipher_sync.catalog(a, keys['schema']),
                        history=cipher_sync.fingerprint(a)['flyway_schema_history'])
        secret = secrets.token_hex(32)
        cfg.update(keys=keys, secret=secret, tables=cipher_sync.TABLES, sequences=cipher_sync.SEQUENCES)
        env = {k: v for k, v in os.environ.items() if k.upper() in LAB_ENV}
        env['DENO_NO_UPDATE_CHECK'] = '1'
        stamp = runs = since = 0

        def capture(*, no_rows=False):
            nonlocal stamp
            stamp = max(int(time.time()) - 1, stamp + 1)
            mac = hmac.digest(secret.encode(), f'oneul-cloud-v1|{stamp}'.encode(), 'sha256').hex()
            request = dict(cfg, stamp=stamp, mac=mac, noRows=no_rows)
            with pg_meter.measure(a, b, request, True) as (routed, meter):
                ports = ','.join('127.0.0.1:' + str(routed[side]['port']) for side in ('source', 'target'))
                proc = subprocess.run([
                    str(deno), 'run', '--no-config', '--node-modules-dir=none', '--cached-only',
                    '--no-prompt', '--allow-env', '--allow-net=' + ports,
                    str(Path(__file__).with_name('cloud_test.mjs')),
                ], env=env, input=json.dumps(routed).encode(), capture_output=True, timeout=55)
            _check(proc.returncode == 0, 'local worker')
            return json.loads(proc.stdout), meter

        def save(version=3, changed=1, *, no_rows=False):
            nonlocal runs, since
            result, meter = capture(no_rows=no_rows)
            runs += 1
            _check(result == dict(runs=runs, changed=changed),
                   'commit ' + str(runs) + ' ' + result.get('error', 'counters'))
            _check(0 < meter['sourceBytes'] and 0 < meter['destBytes']
                   and meter['totalBytes'] <= meter['chargedBytes'], 'meter ' + str(runs))
            meta, rows = _check_receipt(a, b, keys, version, since)
            since = round(meta['at'] * 1000) + 1
            return meta, rows, meter

        def watermark():
            return b.execute('SELECT runs,snapshot,root,pin FROM sr_cloud.state').fetchone()

        def inventory():
            return dict(b.execute('SELECT name,sha256(payload) FROM sr_cloud.parts', binary=True))

        save(version=2, changed=117)
        target, original, slot = _seed(a)
        base, initial, _ = save(version=2, no_rows=True)
        size = len(initial[TABLE])
        _check(140 * 1024 <= size <= 165 * 1024 and max(map(len, initial[TABLE].split(b'\n'))) < 1024,
               'fixture bounds')

        def edit(title):
            _check(a.execute('UPDATE shareroom_pilot.personal_tasks SET title=%s WHERE id=%s',
                             (title, target)).rowcount == 1, 'edit')

        # Repeat precisely the same source edit on either side of promotion.
        labels = ['수정\t' + str(i) + '\n\\N' for i in range(8)]
        edit(labels[0])
        reference, _, baseline = save(version=2, no_rows=True)
        edit(original)
        packed, _, promotion = save()
        _check(base['data'] == packed['data'] and base['parts'].keys() == packed['parts'].keys(),
               'promotion scope')
        updates, touches = [], []
        for index, title in enumerate(labels):
            edit(title)
            new, _, meter = save()
            if index == 0:
                _check(new['data'] == reference['data'], 'paired input')
            touched = sum(x != y for x, y in zip(packed['rows'][TABLE], new['rows'][TABLE]))
            _check(1 <= touched <= 2 and meter['sourceBytes'] < 32 * 1024
                   and meter['chargedBytes'] < baseline['chargedBytes'], 'bounded delta')
            _check({t for t in packed['parts'] if packed['parts'][t] != new['parts'][t]} == {TABLE},
                   'part isolation')
            touches.append(touched)
            updates.append(meter)
            packed = new

        edit(original)
        packed, _, _ = save()
        _check(packed['data'] == base['data'], 'return to original')
        a.execute("""
            INSERT INTO shareroom_pilot.personal_tasks(id,owner_id,title)
            VALUES ('00000000-0000-4000-8000-000000000003',
                    '00000000-0000-4000-8000-000000000001','inserted')
        """)
        after_insert, _, inserted = save()
        _check(a.execute('DELETE FROM shareroom_pilot.personal_tasks WHERE id=%s',
                         (target,)).rowcount == 1, 'delete')
        after_delete, _, deleted = save()
        older, newer = after_insert['rows'][TABLE], after_delete['rows'][TABLE]
        _check(newer[slot] and [i for i in range(32) if older[i] != newer[i]] == [slot],
               'bucket collision')
        stable, rows, heartbeat = save(changed=0)
        _check(stable['parts'] == after_delete['parts'], 'unchanged')
        replay = cloud_lab.replay((stable, rows), binaries, parent, service=service)

        # The two small tables that changed alongside application activity
        # in the operating sample. Check mixed V2/V3 updates in one commit.
        def busy(t):
            with a.transaction():
                a.execute("""INSERT INTO shareroom_pilot.api_traffic_totals VALUES
                    ('00000000-0000-4000-8000-000000000011','2026-01-01',%s,0,0,0)
                    ON CONFLICT (instance) DO UPDATE SET requests=excluded.requests""", (t,))
                a.execute("""INSERT INTO shareroom_pilot.spring_session VALUES
                    ('test-session','test-session',0,%s,1800,1800000,NULL)
                    ON CONFLICT (primary_id) DO UPDATE SET last_access_time=excluded.last_access_time""", (t,))
                a.execute("""UPDATE shareroom_pilot.personal_tasks SET title=%s
                             WHERE title=%s""", ('busy-' + str(t), 'inserted' if t==1 else 'busy-' + str(t-1)))

        concurrent = []
        for t in range(1, 4):
            busy(t)
            _, _, meter = save(changed=3)
            concurrent.append(meter)
        _check(max(m['chargedBytes'] for m in updates) <= 60 * 1024 and
               max(m['chargedBytes'] for m in concurrent) <= 64 * 1024, 'daily headroom')

        checkpoint = watermark(), inventory()
        a.execute("""
            INSERT INTO shareroom_pilot.personal_tasks(id,owner_id,title,memo)
            SELECT lpad(to_hex(n),32,'0')::uuid,'00000000-0000-4000-8000-000000000001',
                   'oversize',repeat('가',990) FROM generate_series(301,440) g(n)
        """)
        failure, _ = capture()
        _check(failure.get('error') == 'transfer' and (watermark(), inventory()) == checkpoint,
               'oversize preserves receipt')
        a.execute("DELETE FROM shareroom_pilot.personal_tasks WHERE title='oversize'")
        _check_receipt(a, b, keys, 3, since - 1)
        save(changed=0)

        # Corrupt one byte in a populated part, then restore the exact fixture
        # bytes. Neither the reader nor a no-change capture may accept it.
        good, = b.execute("SELECT payload FROM sr_cloud.parts WHERE name='personal_tasks'",
                          binary=True).fetchone()
        previous = watermark()
        b.execute("""UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                     WHERE name='personal_tasks'""")
        failure, _ = capture()
        _check(failure.get('error') == 'integrity' and watermark() == previous, 'writer tamper')
        try:
            cloud_restore.read_cloud(b, keys)
        except archive.Refused:
            pass
        else:
            raise AssertionError('cloud rows: reader tamper')
        b.execute("UPDATE sr_cloud.parts SET payload=%s WHERE name='personal_tasks'", (good,))
        a.execute('DELETE FROM shareroom_pilot.personal_tasks')
        empty, rows, cleared = save()
        _check(empty['rows'][TABLE] == [None] * 32 and rows[TABLE] == b'', 'clear all')
        save(changed=0)

        # These narrow rows fit an ordinary copy, but adding two sets of row
        # hashes during the first conversion would exhaust the reservation.
        a.execute("""INSERT INTO shareroom_pilot.spring_session
                     SELECT lpad(to_hex(n),36,'0'), lpad(to_hex(n),36,'0'),
                            0,0,1800,1800000,NULL FROM generate_series(1,1600) f(n)""")
        mixed, rows, dense = save()
        _check('spring_session' not in mixed['rows'] and
               100*1024 < len(rows['spring_session']) < 262144, 'dense fallback')
        with cipher_sync.transaction(a, read=True):
            with a.cursor().copy('COPY shareroom_pilot.spring_session TO STDOUT') as stream:
                _check(b''.join(stream) == rows['spring_session'], 'dense content')
        means = {key: round(sum(m[key] for m in updates) / len(updates), 2) for key in updates[0]}
        return dict(copyBytes=size, initialRows=225, slots=32, baseline=baseline,
                    promotion=promotion, updates=updates, updateMean=means,
                    maxBucketsTouched=max(touches), insert=inserted, delete=deleted,
                    unchanged=heartbeat, cleared=cleared, sameBucketDelete=True,
                    concurrent=concurrent, denseFallback=dense, tamperRejected=True,
                    oversizePreserved=True, commits=runs, replay=replay)
