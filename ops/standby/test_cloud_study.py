"""V49 to V52 transitions and cloud + PC replay. Disposable PG17, loopback clients only."""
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


def legacy(binaries, deno, parent, version=49):
    with cloud_lab.lab(binaries, parent, version=version) as (a, b, cfg):
        action = Capture(a, b, cfg, deno)
        old_count = len(cipher_sync.table_names(version))
        check(action.save()['changed'] == old_count, 'prior initial')
        receipt = action.receipt()
        old_keys = action.keys.copy()
        target = version+1
        migration, = cloud_lab.MIGRATIONS.glob(f'V{target}__*.sql')
        with a.transaction():
            a.execute("SET LOCAL ROLE shareroom_migration")
            a.execute(migration.read_text(encoding='utf8'), prepare=False)
            a.execute("INSERT INTO flyway_schema_history VALUES (%s,true)", (str(target),))
            if target == 52:
                a.execute('GRANT SELECT ON study_goals TO sr_cloud_read')
            elif target == 51:
                a.execute('GRANT SELECT ON community_posts,community_applications,community_blocks,community_flags TO sr_cloud_read')
            else:
                a.execute('GRANT SELECT ON study_intervals,study_timers,study_shares TO sr_cloud_read')
        # The old worker cannot advance after migration. Even correct new pins
        # must never promote an old destination to a newer chain.
        action.save(error={'source'})
        with cipher_sync.transaction(a, read=True):
            action.keys.update(schema=target, shape=cipher_sync.catalog(a, target),
                               history=cipher_sync.fingerprint(a, target)['flyway_schema_history'])
            action.cfg.update(schema=target,tables=cipher_sync.table_names(target))
        action.save(error={'integrity', 'schema'})
        refused(lambda: cloud_restore.read_cloud(b, action.keys))
        check(cloud_restore.read_cloud(b, old_keys) == receipt, 'previous copy changed')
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


def linked_books(db):
    db.execute("""
        INSERT INTO personal_tasks(id,owner_id,title,planned_date)
            VALUES(md5('book')::uuid,md5('v4-user0')::uuid,'개인 공부',CURRENT_DATE);
        UPDATE study_timers SET task_id=md5('book')::uuid;
        UPDATE study_intervals SET task_id=md5('book')::uuid;
        INSERT INTO community_posts VALUES(md5('post')::uuid,md5('v4-user0')::uuid,NULL,'FRIEND',
            'CODING','MORNING','DAILY','FOCUS',now(),now()+interval '1 day',NULL);
        INSERT INTO community_applications VALUES(md5('join')::uuid,md5('post')::uuid,md5('v4-user2')::uuid,
            'ROUTINE','PENDING',now(),now());
        INSERT INTO community_blocks VALUES(md5('block')::uuid,md5('v4-user0')::uuid,md5('v4-user3')::uuid,now());
        INSERT INTO community_flags VALUES(md5('post')::uuid,md5('v4-user4')::uuid,'HIDE',now());
    """,prepare=False)


def restored_books(db, folder):
    result = restored(db, folder)
    with db.transaction(force_rollback=True):
        db.execute('SET LOCAL search_path=shareroom_pilot')
        check(db.execute("""
            SELECT (SELECT count(*) FROM study_timers t
                     JOIN study_intervals i ON i.timer_id=t.id AND i.task_id=t.task_id
                     JOIN personal_tasks p ON p.id=t.task_id AND t.account_id=p.owner_id WHERE p.title='개인 공부'),
                   (SELECT count(*) FROM community_applications WHERE status='APPROVED'),
                   (SELECT count(*) FROM community_flags WHERE reason='HIDE'),
                   (SELECT count(*) FROM community_blocks),
                   (SELECT count(*) FROM pg_trigger WHERE tgenabled='O' AND tgname IN (
                     'erase_account_community','end_leader_recruitment','account_study_records','friendship_study_revoke')),
                   to_regclass('meeting_media_presenter_idx') IS NOT NULL
            """).fetchone()==(1,1,1,1,4,True),'task link, community or presenter index')
        db.execute("DELETE FROM personal_tasks WHERE id=md5('book')::uuid")
        check(db.execute("""SELECT (SELECT count(*) FROM study_timers WHERE task_id IS NULL),
                                   (SELECT count(*) FROM study_intervals WHERE task_id IS NULL)""").fetchone()==(1,1),
              'task deletion must retain both timers and time')
        db.execute("UPDATE accounts SET deleted_at=now() WHERE id=md5('v4-user0')::uuid")
        check(db.execute("""SELECT NOT EXISTS(TABLE community_posts) AND NOT EXISTS(TABLE community_applications)
                       AND NOT EXISTS(TABLE community_flags) AND NOT EXISTS(TABLE community_blocks)""").fetchone()[0],
              'community erasure')
    return dict(result, linked=True, detached=True, community=True, presenterIndex=True)


def study(binaries, deno, parent, version=50):
    with cloud_lab.lab(binaries, parent, version=version) as (a, b, cfg):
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
        if version == 51:
            linked_books(a)
        count = 124 if version == 51 else 120
        expected_delta = 4 if version == 51 else 3
        action = Capture(a, b, cfg, deno)
        out = dict(initial=action.save(), idle=action.save())
        check(out['initial']['changed'] == count and out['idle']['changed'] == 0, 'initial count')
        refused(lambda: cloud_restore.read_cloud(b, dict(action.keys, schema=version-1)))
        for field in ('shape', 'history'):
            original = action.keys[field]
            action.keys[field] = '0' * 64
            action.save(error={'source', 'schema'})
            refused(lambda: cloud_restore.read_cloud(b, action.keys))
            action.keys[field] = original
        with (pc_session(a, 'sr_archive', 'cloud_a') as src,
              pc_session(b, 'sr_cipher_sync', 'offline_trial') as dest):
            key = secrets.token_bytes(32)
            initial = cipher_sync.capture(src, dest, key, None, 6291456, schema=version)
            refused(lambda: cipher_sync.retrieve(dest, key, initial['head'], schema=version-1))
            a.execute("""
                UPDATE study_timers SET deadline=NULL,remaining_ms=840000;
                UPDATE study_intervals SET ends_at=started_at+interval '11 minutes';
                UPDATE study_shares SET mode='TIME';
            """, prepare=False)
            if version == 51:
                a.execute("UPDATE community_applications SET status='APPROVED',updated_at=now()")
            out['delta'] = action.save()
            delta = cipher_sync.capture(src, dest, key, initial['head'], 262144, schema=version)
            check(initial['changed'] == count and out['delta']['changed'] == delta['changed'] == expected_delta,
                  'study delta')
            receipt = action.receipt()
            check(receipt[0]['schema'] == version and receipt[0]['v'] == 4, 'receipt format')
            pc = cipher_sync.retrieve(dest, key, delta['head'], schema=version)
            check(pc[0]['data'] == receipt[0]['data'] and pc[0]['seq'] == receipt[0]['seq'], 'PC mismatch')
        verify = restored_books if version == 51 else restored
        out['cloud'] = cloud_lab.replay(receipt, binaries, parent, service=verify)
        out['pc'] = cloud_lab.replay(pc, binaries, parent, service=verify)
        b.execute("""UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                     WHERE name='study_shares'""")
        action.save(error={'integrity'})
        refused(lambda: cloud_restore.read_cloud(b, action.keys))
        return out


def books(binaries, deno, parent):
    return study(binaries,deno,parent,51)


def older(binaries, deno, parent):
    return legacy(binaries,deno,parent,50)


def before_goals(binaries, deno, parent):
    return legacy(binaries,deno,parent,51)


if __name__ == '__main__':
    if len(sys.argv) != 3:
        sys.exit('usage: test_cloud_study.py PG_BIN DENO')
    with tempfile.TemporaryDirectory() as root:
        for test in (study, legacy, books, older, before_goals):
            print('STUDY_' + test.__name__.upper(), json.dumps(test(*sys.argv[1:], root)), flush=True)
