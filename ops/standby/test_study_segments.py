"""V51 split study history, metered PG17 loopback + replay into a third cluster."""
import json
from pathlib import Path
import sys
import tempfile

import cloud_lab
import cloud_restore
from test_cloud_segments import Capture, check

TABLE = 'study_intervals'


def seed(db, users):
    db.execute(f"""
        INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
        SELECT md5('u'||n)::uuid,'https://lab.invalid','subject-'||n,'synthetic-'||n,'2025-12-31'
        FROM generate_series(0,{users - 1})n;
        INSERT INTO personal_tasks(id,owner_id,title,planned_date)
        SELECT md5('p'||n)::uuid,md5('u'||n)::uuid,'study-'||n,'2026-01-01'
        FROM generate_series(0,{users - 1})n;
    """, prepare=False)


def write(db, start, target, users):
    db.execute(f"""
        WITH items AS (
            SELECT n,n%%{users} AS u,n/{users * 8} AS day,(n%%{users * 8})/{users} AS leg,
                  '2026-01-01 00:00:00.125+00'::timestamptz+make_interval(days=>n/{users * 8},mins=>((n%%{users * 8})/{users})*18,
                    secs=>(n%%{users})*1.217) AS stamp
            FROM generate_series(%s::integer,%s::integer) n
        ) INSERT INTO study_intervals(id,account_id,timer_id,started_at,ends_at,task_id)
          SELECT md5('i'||n)::uuid,md5('u'||u)::uuid,md5('r'||(day*{users * 4}+(leg/2)*{users}+u))::uuid,
                 stamp, stamp+interval '12 minutes 0.123 seconds',
                 (SELECT id FROM personal_tasks WHERE id=md5('p'||u)::uuid) FROM items
    """, (start, target - 1))


def contents(db):
    # Compare typed values as well as counts. COPY order is not stable.
    return db.execute("""
        SELECT count(*),count(DISTINCT i.account_id),count(DISTINCT timer_id),
               count(*) FILTER (WHERE i.account_id=t.owner_id),
               sum(extract(epoch FROM ends_at-started_at)*1000000)::bigint,
               encode(sha256(string_agg(record_send(i),''::bytea ORDER BY i.id)),'hex')
        FROM shareroom_pilot.study_intervals i
        LEFT JOIN shareroom_pilot.personal_tasks t ON t.id=i.task_id
    """).fetchone()


def replay(expected):
    def verify(db, folder):
        actual = contents(db)
        check(actual == expected, 'restored study intervals')
        return dict(rows=actual[0], users=actual[1], timers=actual[2], linked=actual[3], matched=True)
    return verify


def exercise(bin_dir, deno, temp, users=10):
    samples = []
    with cloud_lab.lab(bin_dir, temp, version=51) as (a, b, cfg):
        seed(a, users)
        x = Capture(a, b, cfg, deno)
        prev = 0

        def step(n, label='append', split=True):
            nonlocal prev
            if n > prev:
                write(a, prev, n, users)
            sample = x.save(segments=split)
            rec = x.receipt()
            meta, raw = rec
            check(meta['schema'] == 51 and raw[TABLE].count(b'\n') == n, 'study rows')
            if split:
                check(TABLE in meta['segments'] and TABLE not in meta.get('rows', {}), 'promotion')
                check(meta['sizes'][TABLE] == 0 and len(meta['segments'][TABLE]) <= 10, 'bounded study slots')
            samples.append(dict(sample, rows=n, added=n-prev, label=label,
                                clearBytes=len(raw[TABLE]), slots=len(meta.get('segments', {}).get(TABLE, {}))))
            prev = n
            return rec

        if users == 10:
            step(0, 'legacy empty', False)
            old = step(400, 'legacy packed', False)
            check(TABLE in old[0]['rows'], 'expected V3 history')
            step(401, 'V3 to segments')
            for n in [800, 1200, 1600, 2000, 2400, 2480, 2481, 2482, 2880, 3360, 3440,
                      3840, 4095, 4096, 4097, 4177, 4577, 4977, 5377, 5777, 6177, 6577, 6977, 7200]:
                step(n)
        else:
            # Unconverted large V2 snapshot, including a history that cannot
            # fit the ordinary 256 KiB reservation for a second whole copy.
            step(4096, 'legacy full', False)
            step(4097, 'large V2 to segments')
            for n in range(4400, 12401, 400):
                step(n)
        stable = step(prev, 'idle')
        complete = contents(a)
        check(samples[-1]['changed'] == 0, 'idle')
        a.execute("UPDATE study_intervals SET ends_at=started_at+interval '4 minutes' WHERE id=md5('i1')::uuid")
        moved = step(prev, 'old pause')
        check(sum(v != moved[0]['parts'][k] for k, v in stable[0]['parts'].items()) == 1, 'one changed slot')
        a.execute("DELETE FROM personal_tasks WHERE id=md5('p0')::uuid")
        step(prev, 'old task removed')
        check(contents(a)[3] == prev - prev // users, 'history retained after unlink')
        # Simulate deletion of one account's intervals without changing unrelated records.
        a.execute("DELETE FROM study_intervals WHERE account_id=md5('u1')::uuid")
        remaining = prev - prev // users
        prior_count = prev
        prev = remaining
        rec = step(remaining, 'erasure')
        check(contents(a)[0] == remaining, 'erasure reflected')
        expected = contents(a)
        # Intentionally exceed the transfer ceiling. This must preserve the complete prior snapshot.
        write(a, prior_count, prior_count+2000, users)
        refused = x.save(error={'transfer'})
        check(cloud_restore.read_cloud(b, x.keys) == rec, 'previous receipt changed')
    full = cloud_lab.replay(stable, bin_dir, temp, service=replay(complete))
    restored = cloud_lab.replay(rec, bin_dir, temp, service=replay(expected))
    return dict(users=users, samples=samples, rejected=refused['error'],
                retained=remaining, full=full, restored=restored)


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as work:
        print('STUDY_SEGMENTS', json.dumps(exercise(Path(sys.argv[1]), Path(sys.argv[2]), work)))
