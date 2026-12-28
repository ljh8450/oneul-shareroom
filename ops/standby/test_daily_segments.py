"""Disposable PG17 only. Run from an empty, private directory with age and pg_dump on PATH."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import io
import json
import os
from pathlib import Path
import socket
import subprocess
import tempfile
from threading import Event
import time
from unittest.mock import patch
import zipfile

import psycopg
import archive
import cloud_lab
import daily_segments as segmented
import pg_meter
import schedule
import sync_lab


def refuse(call):
    try:
        call()
    except (archive.Refused, zipfile.BadZipFile):
        return
    raise AssertionError('expected refusal')


def snapshots(reader, recipient, cfg, prior=None, budget=8*1024*1024):
    data = io.BytesIO()
    with zipfile.ZipFile(data, 'w') as current:
        result = segmented.capture(reader, prior, current, recipient, cfg, budget)
    return result, data.getvalue()


def writes(db, day):
    with db.transaction():
        db.execute("""
          WITH posted AS (
            INSERT INTO friend_chat_messages (id,friendship_id,author_id,body,created_at)
            SELECT gen_random_uuid(),md5('friend-'||((i%100)/2))::uuid,
                   md5('actor-'||(i%100))::uuid, repeat('글',12)||'body',
                   timestamptz '2026-12-01 01:00Z' + %s*interval '1 day' + i*interval '0.75 second'
            FROM generate_series(0,14399) i RETURNING id,author_id,created_at
          )
          INSERT INTO write_requests (actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
          SELECT author_id,'postFriendChat',gen_random_uuid(),sha256(uuid_send(id)),jsonb_build_array(id),created_at
          FROM posted
        """.replace('%100','%%100'), (day,))


def create_lab(connect, folder, vault, recipient, *, version=49):
    with connect() as postgres:
        postgres.execute("CREATE DATABASE cloud_a")
    admin = connect('cloud_a')
    cloud_lab._source(connect, admin, version)
    admin.execute("""
        GRANT SELECT ON ALL TABLES IN SCHEMA shareroom_pilot TO sr_archive;
        GRANT SELECT ON ALL SEQUENCES IN SCHEMA shareroom_pilot TO sr_archive;
        ALTER ROLE sr_archive NOINHERIT CONNECTION LIMIT 1;
        INSERT INTO accounts(id, oidc_issuer, oidc_subject, display_name)
        SELECT md5('actor-'||i)::uuid,'https://issuer.invalid','test-'||i,'테스트'
        FROM generate_series(0,99) i;
        INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
        SELECT md5('friend-'||i)::uuid,md5('actor-'||(2*i))::uuid,md5('actor-'||(2*i+1))::uuid,
               now()-interval '2 days',now()-interval '1 day' FROM generate_series(0,49) i;
    """, prepare=False)
    client = cloud_lab._client(admin, 'sr_archive')
    port = pg_meter._port(admin, client, 'cloud_a')
    access = dict(host='127.0.0.1', hostaddr='127.0.0.1', port=port, dbname='cloud_a',
                  user='sr_archive', require_auth='scram-sha-256', sslmode='disable',
                  gssencmode='disable', password=client['password'], autocommit=True)
    password = folder/'lab-password'
    with os.fdopen(os.open(password, os.O_EXCL | os.O_WRONLY | os.O_CREAT, 0o600), 'w') as f:
        f.write(f"127.0.0.1:{port}:cloud_a:sr_archive:{client['password']}\n")
    test_env = dict(archive.clean_env(), PGUSER='sr_archive', PGHOST='127.0.0.1', PGDATABASE='cloud_a',
                    PGPORT=str(port), PGPASSFILE=str(password), PGSSLMODE='disable')
    with patch('archive.source_env', return_value=test_env):
        _, seed = archive.publish(vault, recipient, 2_000_000)
    return admin, access, seed


def relation_sizes(db):
    db_size, app_size, chat, retry = db.execute("""
        SELECT pg_database_size(current_database()),
               sum(pg_total_relation_size(oid))::bigint,
               pg_total_relation_size('shareroom_pilot.friend_chat_messages'),
               pg_total_relation_size('shareroom_pilot.write_requests')
        FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='r'
    """).fetchone()
    return dict(databaseBytes=db_size, tablesIncludingIndexes=app_size, messages=chat, writes=retry)


def test(binaries, folder, days):
    archive.private(folder)
    vault = folder/'vault'
    vault.mkdir(mode=0o700)
    identity, other, public = folder/'key', folder/'other', folder/'recipient'
    for key in (identity, other):
        subprocess.run([archive.executable('age-keygen'), '-o', str(key)], check=True,
                       env=archive.clean_env(), stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    public.write_bytes(subprocess.check_output([archive.executable('age-keygen'), '-y', str(identity)],
                                              env=archive.clean_env(), stderr=subprocess.DEVNULL))
    with sync_lab.cluster(binaries, folder) as connect, sync_lab._without_pg_env():
        admin, access, seed = create_lab(connect, folder, vault, public)
        cfg = dict(schema=49, ddl_bundle=seed.name, ddl_sha256=(seed/archive.CHECKSUM).read_text()[:64],
                   max_snapshot_bytes=320_000_000)
        refuse(lambda: segmented.seed_check(vault, dict(cfg, ddl_sha256='0'*64)))
        total = repeated = parts = measured = peak_plan = peak_db = peak_zip = 0
        slowest = 0
        previous = None
        sizes = {'0': relation_sizes(admin)}
        started = time.monotonic()
        for day in range(days):
            writes(admin, day)
            if day == 0 or day == days - 1:
                sizes[str(day + 1)] = relation_sizes(admin)
            with socket.socket() as listener, ThreadPoolExecutor(max_workers=1) as pool:
                listener.bind(('127.0.0.1', 0))
                listener.listen(1)
                listener.settimeout(0.25)
                stop = Event()
                meter = pool.submit(pg_meter._relay, listener, access['port'], stop)
                try:
                    tick = time.monotonic()
                    with psycopg.connect(**dict(access, port=listener.getsockname()[1])) as src:
                        with zipfile.ZipFile(io.BytesIO(previous)) if previous else segmented.nullcontext() as old:
                            report, current = snapshots(src, public, cfg, old)
                    response = meter.result(timeout=10)
                finally:
                    stop.set()
            measured += response
            slowest = max(slowest, time.monotonic()-tick)
            peak_db = max(peak_db, response)
            peak_plan = max(peak_plan, report['plannedCopyBytes'])
            peak_zip = max(peak_zip, len(current))
            total += report['copyBytes']
            repeated += report['allCopyBytes']
            if day:
                assert report['reused'] >= day * 2 and report['copied'] == 3
            parts += report['reused']
            previous = current
        assert measured >= total and parts >= days*(days-1)
        assert admin.execute("SELECT count(*) FROM write_requests").fetchone()[0] == days*14400

        # Every absent day must disappear, and modifying an old row invalidates its whole bucket.
        with psycopg.connect(**access) as src, zipfile.ZipFile(io.BytesIO(previous)) as old:
            quiet, _ = snapshots(src, public, cfg, old)
            assert quiet['copied'] == quiet['copyBytes'] == 0
            refuse(lambda: segmented.retrieve(old, other, cfg['ddl_sha256']))
            refuse(lambda: segmented.retrieve(old, identity, 'a'*64))
            refuse(lambda: snapshots(src, public, dict(cfg, ddl_sha256='b'*64), old))
            refuse(lambda: snapshots(src, public, dict(cfg, schema=48), old))
            admin.execute("""
                DELETE FROM write_requests WHERE created_at < '2026-12-02 00:00:00+00';
                UPDATE friend_chat_messages SET body='고친 글' WHERE sequence=1;
                UPDATE accounts SET display_name='검증' WHERE oidc_subject='test-1'
            """, prepare=False)
            refuse(lambda: snapshots(src, public, cfg, old, 20))
            delta, pack = snapshots(src, public, cfg, old)
            assert delta['copied'] == 2
            with zipfile.ZipFile(io.BytesIO(pack)) as new:
                meta, data = segmented.retrieve(new, identity, cfg['ddl_sha256'])
            assert len(data['write_requests'].splitlines()) == (days-1)*14400
            assert b'\xea\xb3\xa0\xec\xb9\x9c' in data['friend_chat_messages']
            assert meta['data'] == segmented.sync.fingerprint(admin)
            del data, pack

        # Exercise atomic publication and scheduler pin independently of the in-memory loop.
        fixture = vault/('segments-20261201T000000Z-'+'1'*24)
        fixture.mkdir(mode=0o700)
        (fixture/segmented.NAME).write_bytes(previous)
        prior_pin = segmented.sync.digest(previous)
        del previous, current
        with patch('archive.source_env', return_value={}), patch(
                'daily_segments.source', side_effect=lambda _: psycopg.connect(**access)):
            target, pin, stats = segmented.publish(vault, public, cfg, 10_000_000, (fixture.name,prior_pin))
            assert stats['copied'] == 2
            refuse(lambda: segmented.publish(vault, public, cfg, 10_000_000, (target.name, '0'*64)))
        assert schedule.integrity(vault, target.name, False, pin) == 'ok'
        assert schedule.integrity(vault, target.name, False, '0'*64) == 'invalid'
        # An offline replay still works with the entire prior snapshot unavailable.
        fixture.rename(vault/'earlier-archived')
        t = time.monotonic()
        result = segmented.restore(target, pin, seed, identity, binaries, folder)
        elapsed = time.monotonic()-t
        assert result['matchedTables'] == 117 and result['matchedSequences'] == 13
        with (target/segmented.NAME).open('r+b') as damaged:
            damaged.write(b'!')
        assert schedule.integrity(vault, target.name, False, pin) == 'invalid'
        refuse(lambda: segmented._checked(target, pin))
        print('SEGMENT_TEST', json.dumps(dict(days=days, messages=days*14400, copyBytes=total,
            repeatedCopyBytes=repeated, dbResponses=measured, reusedParts=parts, quietCopy=0,
            peakPlanned=peak_plan, peakDbResponse=peak_db, peakStored=peak_zip, slowest=round(slowest,2),
            sourceSizes=sizes,
            changedOldParts=delta['copied'], restoreSeconds=round(elapsed,2), matchedTables=117,
            matchedSequences=13, totalSeconds=round(time.monotonic()-started,2), production='unassessed')))


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('binaries', type=Path)
    parser.add_argument('--days', type=int, default=3, choices=range(2,32))
    args = parser.parse_args()
    if not __debug__:
        raise SystemExit('assertions required')
    with tempfile.TemporaryDirectory() as location:
        test(args.binaries, Path(location).resolve(), args.days)
