"""PG17-only PC V52 drill for mixed 10-minute chat/request and daily study slices."""
import json
import os
import sys
import tempfile
from unittest.mock import patch

import psycopg
import cipher_sync as sync
import cloud_lab
import pg_meter
import sync_lab
from test_pc_study import client, grow, refusal, seed

SERIES = ('friend_chat_messages', 'write_requests', 'meeting_chat_messages', 'team_chat_messages')
TABLES = (*SERIES, sync.STUDY, 'study_goals')
LARGE = 4 * 1024**2


def prepare(a):
    seed(a)
    a.execute("""
        INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
            VALUES(md5('room')::uuid,md5('u0')::uuid,md5('u1')::uuid,'2025-12-31','2025-12-31');
        INSERT INTO teams(id,name) VALUES(md5('team')::uuid,'Synthetic');
        INSERT INTO memberships(id,team_id,account_id,role,joined_at)
            VALUES(md5('member')::uuid,md5('team')::uuid,md5('u0')::uuid,'LEADER','2025-12-31');
        INSERT INTO meetings(id,team_id,title,status)
            VALUES(md5('meeting')::uuid,md5('team')::uuid,'Synthetic','UNSCHEDULED');
        INSERT INTO study_goals(account_id,version,daily,plan_date,minutes)
            VALUES(md5('u0')::uuid,1,180,'2026-01-01',jsonb_build_object(md5('p0')::uuid,45))
    """, prepare=False)


def post(a, first, last):
    # Seven characters needing COPY escaping, UTF-8 and repeated timestamps in a slice.
    a.execute(r"""
        WITH items AS (
            INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
            SELECT md5('msg'||n)::uuid,md5('room')::uuid,md5('u0')::uuid,
                   E'한글\\\t\n\r\b\f\013"'||n, '2026-01-01 00:00+00'::timestamptz +
                   make_interval(mins=>n/25) FROM generate_series(%s::int,%s::int) n
            RETURNING id,author_id,created_at
        ) INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
          SELECT author_id,'postFriendChat',id,sha256(uuid_send(id)),jsonb_build_array(id),created_at
          FROM items
    """, (first, last))


def team(a):
    a.execute("""
        WITH items AS (
            INSERT INTO team_chat_messages(id,team_id,author_membership_id,body,created_at)
            SELECT gen_random_uuid(),md5('team')::uuid,md5('member')::uuid,'team',
                   '2026-01-01 00:10+00'::timestamptz + n*interval '1 microsecond'
            FROM generate_series(-1,1) n RETURNING *
        ) INSERT INTO meeting_chat_messages(id,team_id,meeting_id,author_membership_id,body,created_at)
          SELECT gen_random_uuid(),team_id,md5('meeting')::uuid,author_membership_id,'meeting',created_at
          FROM items
    """)


def check_index(key):
    name = 'write_requests'
    row = b'row\n'
    part = sync.seal(key, name+'/3', row)
    slot = [3, sync.digest(row), len(row), len(part), sync.digest(part)]

    def read(slots, raw):
        prefix = sync.seal(key, sync._directory(name), json.dumps(slots).encode())
        payload = prefix + part * len(slots)
        meta = dict(series={name: len(prefix)}, parts={name: [sync.digest(payload), len(payload)]},
                    sizes={name: raw})
        return sync._segment_read(key, meta, payload, name)

    assert read([slot], len(row)) == row
    refusal(lambda: read([], 0), 'study-index')
    refusal(lambda: read([slot, slot], 2*len(row)), 'study-index')
    refusal(lambda: read([slot], len(row)+1), 'study-index')


def corruption(b, key, pin, meta):
    name = 'write_requests'
    payload, = b.execute("SELECT payload FROM sr_cipher.parts WHERE name=%s", (name,)).fetchone()
    broken = payload[:-1] + bytes([payload[-1] ^ 1])
    refusal(lambda: sync._segment_read(key, meta, broken, name), 'study-checksum')
    with b.transaction(force_rollback=True):
        b.execute("UPDATE sr_cipher.parts SET payload=%s WHERE name=%s", (broken, name))
        refusal(lambda: sync.head(b, key, pin, schema=52), 'inventory')
    for invalid in ({}, {'study_goals': 42}, {name: True}, {name: 27}, {name: sync.MAX_DIRECTORY+1}):
        with b.transaction(force_rollback=True):
            blob = sync.seal(key, sync.HEAD, json.dumps(dict(meta, series=invalid)).encode())
            b.execute("UPDATE sr_cipher.parts SET payload=%s WHERE name=%s", (blob, sync.HEAD))
            refusal(lambda: sync.head(b, key, sync.digest(blob), schema=52), 'format')


def exercise(binaries, folder):
    assert sync.SERIES == set(SERIES)
    check_index(os.urandom(32))
    with cloud_lab.lab(binaries, folder, version=52) as (a, b, _):
        prepare(a)
        key = os.urandom(32)
        cfg = dict(source=cloud_lab._client(a, 'sr_archive'), target=cloud_lab._client(b, 'sr_cipher_sync'))
        pin, log = None, []

        def save(step, limit=262144):
            nonlocal pin
            reserved = []
            def reserve(n):
                reserved.append(n)
                return limit
            with pg_meter.measure(a, b, cfg, True) as (link, reading), sync_lab._without_pg_env():
                with client(link['source'], 'sr_archive') as src, client(link['target'], 'sr_cipher_sync') as dest:
                    stats = sync.capture(src, dest, key, pin, limit, schema=52, reserve_copy=reserve)
            pin = stats.pop('head')
            with sync_lab._without_pg_env(), client(cfg['target'], 'sr_cipher_sync') as dest:
                meta, data = sync.retrieve(dest, key, pin, schema=52)
            assert meta['data'] == sync.fingerprint(a, 52) and meta['seq'] == sync.sequences(a)
            with sync.transaction(a, read=True):
                for table in TABLES:
                    with a.cursor().copy(f'COPY shareroom_pilot.{table} TO STDOUT') as cp:
                        assert sorted(data[table].splitlines()) == sorted(b''.join(cp).splitlines()), table
            assert reserved and reserved[0] <= limit and stats['copyBytes'] <= stats['clearBytes'] <= limit
            assert reading['totalBytes'] <= 65536 + stats['clearBytes']
            log.append(dict(step=step, version=meta['v'], indexes=meta.get('series', {}),
                            rows={t: data[t].count(b'\n') for t in TABLES}, study=meta.get('study', 0),
                            rawBytes=sum(len(data[t]) for t in TABLES), reserved=reserved[0],
                            measured=reading['totalBytes'], **stats))
            print(json.dumps(log[-1]), flush=True)
            return meta, data

        assert save('empty')[0]['v'] == 1
        # Simulate pre-v3 V52: write unsplit non-empty chat/request tables.
        post(a, 0, 4094)
        team(a)
        with patch.object(sync, 'SERIES', frozenset()):
            assert save('legacy-v1', LARGE)[0]['v'] == 1
        assert save('legacy-v1-idle')[0]['v'] == 1
        grow(a, 0, 4097)
        assert save('legacy-v2', LARGE)[0]['v'] == 2
        assert save('legacy-v2-idle')[0]['v'] == 2
        post(a, 4095, 4095)
        prior = sync.inventory(b)
        with patch.object(psycopg.Cursor, 'copy', side_effect=AssertionError('premature COPY')):
            refusal(lambda: save('over-budget'), 'transfer-limit')
        assert sync.inventory(b) == prior
        mixed, _ = save('promote-4096', LARGE)
        assert mixed['v'] == 3 and mixed['study'] and set(mixed['series']) == set(SERIES[:2])
        assert log[-1]['reserved'] > log[-1]['copyBytes']
        assert log[-1]['clearBytes'] > log[-1]['copyBytes']
        post(a, 4096, 4096)
        team(a)
        grow(a, 4097, 4098)
        a.execute('UPDATE study_goals SET version=2,daily=240')
        combined = save('mixed-4097')
        meta, data = combined
        assert meta['v'] == 3 and meta['study'] and set(meta['series']) == set(SERIES)
        assert log[-1]['copyBytes'] < 65536
        assert data['write_requests'].count(b'\n') == data['friend_chat_messages'].count(b'\n') == 4097
        for name in SERIES[2:]:
            blob, = b.execute("SELECT payload FROM sr_cipher.parts WHERE name=%s", (name,)).fetchone()
            slots = sync._segment_index(key, meta, blob[:meta['series'][name]], name)
            assert list(slots) == [2945376, 2945377]  # 2026-01-01 00:00 and 00:10 UTC
        corruption(b, key, pin, meta)
        save('idle')
        assert log[-1]['changed'] == log[-1]['clearBytes'] == 0

        a.execute("""
            UPDATE friend_chat_messages SET body='edited' WHERE id=md5('msg1')::uuid;
            UPDATE write_requests SET result_resource_ids='[]' WHERE request_key=md5('msg1')::uuid;
            UPDATE study_intervals SET ends_at=started_at WHERE id=md5('i1')::uuid;
            UPDATE team_chat_messages SET created_at='2025-12-31 23:59+00' WHERE sequence=3;
            DELETE FROM meeting_chat_messages WHERE sequence=1
        """, prepare=False)
        prior = sync.inventory(b)
        with patch.object(sync, 'inventory_stamp', side_effect=[sync.inventory_stamp(b), (0, bytes(32))]):
            refusal(lambda: save('rollback'), 'write-check')
        assert sync.inventory(b) == prior
        save('past-edit-move-delete')
        assert log[-1]['changed'] == 5 and log[-1]['copyBytes'] < 131072
        for table in SERIES[:2]:
            a.execute(f"""DELETE FROM {table} WHERE created_at>='2026-01-01 00:10+00'
                          AND created_at<'2026-01-01 00:20+00'""")
        save('remove-entire-slice')
        assert log[-1]['changed'] == 2 and log[-1]['copyBytes'] == 0
        a.execute('DELETE FROM team_chat_messages')
        after_delete = save('remove-table-contents')
        assert set(after_delete[0]['series']) == set(SERIES[:3])
        assert log[-1]['rows']['write_requests'] == 3847 and log[-1]['copyBytes'] == 0
        for table in SERIES[:3]:
            a.execute(f'DELETE FROM {table}')
        assert save('remove-all-series')[0]['v'] == 2
        a.execute('DELETE FROM study_intervals')
        assert save('remove-study')[0]['v'] == 1
        post(a, 0, 1)
        no_study, _ = save('series-without-study')
        assert no_study['v'] == 3 and 'study' not in no_study

        # A sparse historical ledger may outgrow the encrypted directory. Only
        # that table should switch to a whole image, and only with enough budget.
        a.execute("""
            INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
            SELECT md5('u0')::uuid,'saveGoal',md5('req'||n)::uuid,sha256(int4send(n)),'[]',
                   '2026-01-01 00:00+00'::timestamptz + n*interval '10 minutes'
            FROM generate_series(1,2047) n
        """)
        full, _ = save('full-index-2048', LARGE)
        assert set(full['series']) == set(SERIES[:2])
        a.execute("""UPDATE write_requests SET created_at='2026-04-01 00:00+00'
                     WHERE request_key=md5('msg1')::uuid""")
        prior = sync.inventory(b)
        with patch.object(psycopg.Cursor, 'copy', side_effect=AssertionError('premature COPY')):
            refusal(lambda: save('fallback-over-budget'), 'transfer-limit')
        assert sync.inventory(b) == prior
        fallback, tables = save('fallback-2049', LARGE)
        assert set(fallback['series']) == {SERIES[0]}
        assert log[-1]['copyBytes'] == len(tables['write_requests'])
        a.execute("DELETE FROM write_requests WHERE request_key=md5('msg1')::uuid")
        again, _ = save('resegment-2048', LARGE)
        assert set(again['series']) == set(SERIES[:2])

    replay = cloud_lab.replay(combined, binaries, folder)
    erased = cloud_lab.replay(after_delete, binaries, folder)
    return dict(cases=log, replay=replay, afterDeletion=erased, rollback=True, corruption=True, overBudget=True)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as temp:
        print('PC_SERIES', json.dumps(exercise(sys.argv[1], temp)))
