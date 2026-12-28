"""PG17 disposable study backup drill with an optional compatible V51 predecessor."""
import json
import os
import sys
import tempfile
from unittest.mock import patch

import psycopg
import archive
import cipher_sync as sync
import cloud_lab
import pg_meter
import sync_lab


def seed(a):
    a.execute("""
        INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
          SELECT md5('u'||n)::uuid,'https://lab.invalid','study-user-'||n,'synthetic-'||n
            FROM generate_series(0,49) n;
        INSERT INTO personal_tasks(id,owner_id,title,planned_date)
          SELECT md5('p'||n)::uuid,md5('u'||n)::uuid,'study-'||n,'2026-01-01'
            FROM generate_series(0,49) n;
        """, prepare=False)


def grow(a, start, stop, users=10):
    a.execute("""
        WITH items AS (
            SELECT n,n%%%(users)s AS u,
                  '2026-01-01 00:00:00.125+00'::timestamptz +
                  make_interval(days=>n/(8*%(users)s), mins=>((n/%(users)s)%%8)*18,
                                secs=>(n%%%(users)s)*1.217) AS at
            FROM generate_series(%(lo)s::integer,%(hi)s::integer) n
        ) INSERT INTO study_intervals(id,account_id,timer_id,started_at,ends_at,task_id)
          SELECT md5('i'||n)::uuid,md5('u'||u)::uuid,md5('t'||(n/(2*%(users)s))||'-'||u)::uuid,
                 at, at+interval '12 minutes 0.123 seconds',md5('p'||u)::uuid FROM items
    """, dict(lo=start, hi=stop-1, users=users))


def replayed(db, folder):
    with db.transaction(force_rollback=True):
        db.execute('SET LOCAL search_path=shareroom_pilot')
        rows, users, tasks = db.execute("""
            SELECT count(*), count(DISTINCT account_id), count(task_id) FROM study_intervals
            """).fetchone()
    return dict(rows=rows, users=users, linked=tasks)


def refusal(op, reason):
    try:
        op()
    except archive.Refused as exc:
        assert str(exc) == reason, str(exc)
        return
    raise AssertionError(reason)


def client(cfg, role):
    return psycopg.connect(host='127.0.0.1', hostaddr='127.0.0.1', port=cfg['port'],
                           user=role, dbname=cfg['database'], password=cfg['password'],
                           autocommit=True, require_auth='scram-sha-256', connect_timeout=5,
                           gssencmode='disable', sslmode='disable')


def exercise(binaries, folder, prior=None):
    with cloud_lab.lab(binaries, folder, version=51) as (a, b, _):
        seed(a)
        key = os.urandom(32)
        cfg = dict(source=cloud_lab._client(a, 'sr_archive'), target=cloud_lab._client(b, 'sr_cipher_sync'))
        pin, log = None, []

        def save(step, limit=262144, *, module=sync):
            nonlocal pin
            reserved = []
            def reserve(n):
                reserved.append(n)
                return limit
            with pg_meter.measure(a, b, cfg, True) as (link, reading), sync_lab._without_pg_env():
                with client(link['source'], 'sr_archive') as src, client(link['target'], 'sr_cipher_sync') as dest:
                    stats = module.capture(src, dest, key, pin, limit, schema=51, reserve_copy=reserve)
            pin = stats.pop('head')
            with sync_lab._without_pg_env(), client(cfg['target'], 'sr_cipher_sync') as dest:
                receipt = sync.retrieve(dest, key, pin, schema=51)
            meta, data = receipt
            assert meta['data'] == sync.fingerprint(a, 51) and meta['seq'] == sync.sequences(a)
            with sync.transaction(a, read=True), a.cursor().copy('COPY shareroom_pilot.study_intervals TO STDOUT') as cp:
                assert sorted(data[sync.STUDY].splitlines()) == sorted(b''.join(cp).splitlines())
            assert reserved and reserved[0] <= stats['clearBytes'] <= limit
            if module is sync:
                assert stats['copyBytes'] <= stats['clearBytes']
                assert reading['totalBytes'] <= 65536 + stats['clearBytes']
                if step in ('first', 'transition', 'removed-task'):
                    assert stats['clearBytes'] > stats['copyBytes']
            count = data[sync.STUDY].count(b'\n')
            log.append(dict(step=step, rows=count, version=meta['v'], daysIndex=meta.get('study',0),
                            rawBytes=len(data[sync.STUDY]), reserved=reserved[0], measured=reading['totalBytes'],
                            **stats))
            print(json.dumps(log[-1]), flush=True)
            return receipt

        if prior:
            grow(a, 0, 4097)
            assert save('old-4097', 6*1024**2, module=prior)[0]['v'] == 1
            assert save('legacy-idle')[0]['v'] == 1
            grow(a, 4097, 4098)
            previous = sync.inventory(b)
            with patch.object(psycopg.Cursor, 'copy', side_effect=AssertionError('premature COPY')):
                refusal(lambda: save('over-budget'), 'transfer-limit')
            assert previous == sync.inventory(b)
            assert save('transition', 2*1024**2)[0]['v'] == 2
        else:
            assert save('empty', 6*1024**2)[0]['v'] == 1
            grow(a, 0, 3360)
            # Enough for COPY alone, but not its directory and per-row framing.
            with sync.transaction(a, read=True), a.cursor().copy('COPY shareroom_pilot.study_intervals TO STDOUT') as cp:
                raw_only = sum(map(len, cp))
            with patch.object(psycopg.Cursor, 'copy', side_effect=AssertionError('premature COPY')):
                refusal(lambda: save('metadata-over-budget', raw_only), 'transfer-limit')
            save('first', 1024**2)
            for lo,hi in ((3360,3440),(3440,4096),(4096,4097),(4097,4098)):
                grow(a, lo, hi)
                assert save('append-'+str(hi))[0]['v'] == 2
        for lo,hi in ((4098,4800),(4800,5840),(5840,6720),(6720,7200),(7200,7201)):
            grow(a, lo, hi)
            save('append-'+str(hi))
        assert log[-1]['copyBytes'] < 256
        before = save('idle')
        assert log[-1]['changed'] == 0 and log[-1]['clearBytes'] == 0
        a.execute("UPDATE study_intervals SET ends_at=started_at WHERE id=md5('i81')::uuid")
        save('past-pause')
        assert log[-1]['copyBytes'] < 17000
        a.execute("DELETE FROM study_intervals WHERE started_at::date='2026-01-02'")
        save('removed-day')
        assert log[-1]['clearBytes'] == 0
        a.execute("DELETE FROM personal_tasks WHERE id=md5('p9')::uuid")
        previous = sync.inventory(b)
        refusal(lambda: save('over-budget'), 'transfer-limit')
        assert previous == sync.inventory(b)
        save('removed-task', 2*1024**2)
        a.execute("UPDATE accounts SET deleted_at=now() WHERE id=md5('u8')::uuid")
        latest = save('account-erasure', 2*1024**2)
        assert latest[1][sync.STUDY].count(b'\n') == 6409
        old = sync.inventory(b)
        a.execute("UPDATE study_intervals SET ends_at=started_at WHERE id=md5('i1')::uuid")
        with patch.object(sync, 'inventory_stamp', side_effect=[sync.inventory_stamp(b), (125,bytes(32))]):
            refusal(lambda: save('rollback'), 'write-check')
        assert sync.inventory(b) == old
        with b.transaction(force_rollback=True):
            b.execute("UPDATE sr_cipher.parts SET payload=set_byte(payload,1,get_byte(payload,1)#1) "
                      "WHERE name='study_intervals'")
            assert sync.inventory_stamp(b) != sync.expected_stamp(old)
            refusal(lambda: sync.head(b, key, pin, schema=51), 'inventory')
        payload, = b.execute("SELECT payload FROM sr_cipher.parts WHERE name='study_intervals'").fetchone()
        bad = payload[:-1] + bytes([payload[-1] ^ 1])
        refusal(lambda: sync._segment_read(key, latest[0], bad, sync.STUDY), 'study-checksum')
        a.execute('DELETE FROM study_intervals')
        assert save('erased-all')[0]['v'] == 1
    restored, erased = (cloud_lab.replay(r, binaries, folder, service=replayed)
                        for r in (before, latest))
    assert restored['serviceResult'] == dict(rows=7201,users=10,linked=7201)
    assert erased['serviceResult'] == dict(rows=6409,users=9,linked=5697)
    return dict(cases=log, replay=restored, afterDeletion=erased, rollback=True)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as temp:
        print('PC_STUDY', json.dumps(exercise(sys.argv[1], temp)))
