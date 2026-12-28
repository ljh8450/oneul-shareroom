"""V49 preservation and V50 cloud + PC replay. Disposable PG17, loopback clients only."""
import json
from pathlib import Path
import secrets
import sys
import tempfile

import psycopg

import archive
import cipher_sync
import cloud_lab
import cloud_restore
import pg_meter
from sync_lab import _without_pg_env
from test_cloud_segments import Capture, check, post, prepare


def refused(call):
    try:
        call()
    except archive.Refused:
        return
    raise AssertionError('accepted a mismatched snapshot')


def legacy(binaries, deno, parent):
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        action = Capture(a, b, cfg, deno)
        check(action.save()['changed'] == 117, 'V49 initial')
        receipt = action.receipt()
        old_keys = action.keys.copy()
        migration, = cloud_lab.MIGRATIONS.glob('V50__*.sql')
        with a.transaction():
            a.execute("SET LOCAL ROLE shareroom_migration")
            a.execute(migration.read_text(encoding='utf8'), prepare=False)
            a.execute("INSERT INTO flyway_schema_history VALUES ('50',true)")
            a.execute('GRANT SELECT ON study_intervals,study_timers,study_shares TO sr_cloud_read')
        # The old worker cannot advance after migration. Even correct new pins
        # must never promote an old destination to a V50 chain.
        action.save(error={'source'})
        with cipher_sync.transaction(a, read=True):
            action.keys.update(schema=50, shape=cipher_sync.catalog(a, 50),
                               history=cipher_sync.fingerprint(a, 50)['flyway_schema_history'])
        action.save(error={'integrity', 'schema'})
        refused(lambda: cloud_restore.read_cloud(b, action.keys))
        check(cloud_restore.read_cloud(b, old_keys) == receipt, 'V49 changed')
        return cloud_lab.replay(receipt, binaries, parent)


def pc_session(db, user, name):
    login = cloud_lab._client(db, user)
    port = pg_meter._port(db, login, name)
    with _without_pg_env():
        return psycopg.connect(host='127.0.0.1', hostaddr='127.0.0.1', port=port,
                               user=user, dbname=name, password=login['password'],
                               autocommit=True, require_auth='scram-sha-256', connect_timeout=5,
                               gssencmode='disable', sslmode='disable')


def restored(db, _parent):
    with db.transaction(force_rollback=True):
        db.execute('SET LOCAL search_path=shareroom_pilot')
        check(db.execute("""SELECT (SELECT count(*) FROM study_timers
                                    WHERE deadline IS NULL AND remaining_ms=840000),
                           (SELECT count(*) FROM study_intervals
                                    WHERE ends_at - started_at = interval '11 minutes'),
                           (SELECT count(*) FROM study_shares WHERE mode='TIME'),
                           (SELECT count(*) FROM friend_chat_messages)""").fetchone()
              == (1, 1, 1, 2), 'timer, history, visibility or chat')
        db.execute("UPDATE friendships SET ended_at=now() WHERE id=md5('v4-room0')::uuid")
        check(db.execute('SELECT NOT EXISTS(TABLE study_shares)').fetchone()[0], 'friendship revoke')
        db.execute("UPDATE accounts SET deleted_at=now() WHERE id=md5('v4-user0')::uuid")
        check(db.execute('SELECT NOT EXISTS(TABLE study_timers) AND NOT EXISTS(TABLE study_intervals)')
              .fetchone()[0], 'owner erasure')
    return dict(paused=True, history=True, chat=True, revoke=True, erasure=True)


def study(binaries, deno, parent):
    with cloud_lab.lab(binaries, parent, version=50) as (a, b, cfg):
        prepare(a)
        post(a, 0, 2, 0)
        a.execute("""
            INSERT INTO study_timers VALUES
                (md5('v4-user0')::uuid,md5('timer')::uuid,25,1500000,now()+interval '14 minutes');
            INSERT INTO study_intervals VALUES
                (md5('interval')::uuid,md5('v4-user0')::uuid,md5('timer')::uuid,
                 now()-interval '11 minutes',now()+interval '14 minutes');
            INSERT INTO study_shares VALUES
                (md5('v4-room0')::uuid,md5('v4-user0')::uuid,'BOTH',now());
        """, prepare=False)
        action = Capture(a, b, cfg, deno)
        out = dict(initial=action.save(), idle=action.save())
        check(out['initial']['changed'] == 120 and out['idle']['changed'] == 0, 'V50 count')
        refused(lambda: cloud_restore.read_cloud(b, dict(action.keys, schema=49)))
        for field in ('shape', 'history'):
            original = action.keys[field]
            action.keys[field] = '0' * 64
            action.save(error={'source', 'schema'})
            refused(lambda: cloud_restore.read_cloud(b, action.keys))
            action.keys[field] = original
        with (pc_session(a, 'sr_archive', 'cloud_a') as src,
              pc_session(b, 'sr_cipher_sync', 'offline_trial') as dest):
            key = secrets.token_bytes(32)
            initial = cipher_sync.capture(src, dest, key, None, 6291456, schema=50)
            refused(lambda: cipher_sync.retrieve(dest, key, initial['head'], schema=49))
            a.execute("""
                UPDATE study_timers SET deadline=NULL,remaining_ms=840000;
                UPDATE study_intervals SET ends_at=started_at+interval '11 minutes';
                UPDATE study_shares SET mode='TIME';
            """, prepare=False)
            out['delta'] = action.save()
            delta = cipher_sync.capture(src, dest, key, initial['head'], 262144, schema=50)
            check(initial['changed'] == 120 and out['delta']['changed'] == delta['changed'] == 3,
                  'study delta')
            receipt = action.receipt()
            check(receipt[0]['schema'] == 50 and receipt[0]['v'] == 4, 'receipt format')
            pc = cipher_sync.retrieve(dest, key, delta['head'], schema=50)
            check(pc[0]['data'] == receipt[0]['data'] and pc[0]['seq'] == receipt[0]['seq'], 'PC mismatch')
        out['cloud'] = cloud_lab.replay(receipt, binaries, parent, service=restored)
        out['pc'] = cloud_lab.replay(pc, binaries, parent, service=restored)
        b.execute("""UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                     WHERE name='study_shares'""")
        action.save(error={'integrity'})
        refused(lambda: cloud_restore.read_cloud(b, action.keys))
        return out


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit('usage: test_cloud_study.py PG_BIN DENO')
    with tempfile.TemporaryDirectory() as root:
        for test in (study, legacy):
            print('STUDY_' + test.__name__.upper(), json.dumps(test(*sys.argv[1:], root)), flush=True)
