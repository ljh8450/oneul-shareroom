"""V48 and V49 PG17 A/B, local Deno worker, isolated schema replay. No production inputs."""
import json
import random
import sys
import tempfile
from uuid import UUID

import archive
import cipher_sync
import cloud_lab
import cloud_restore
from test_cloud_segments import Capture, post, prepare


BODY = 100 * 1024
DAY = 32 * 1024 * 1024


def check(condition, reason):
    if not condition:
        raise AssertionError('cloud-files: ' + reason)


def asset(db, seq, body, owner=0, parent=None):
    db.execute("""
        INSERT INTO file_assets(id, root_id, source_file_id, version, owner_id, kind,
                                name, content_type, content, size, created_at)
        VALUES (%s,%s,%s,%s,md5('v4-user'||%s::text)::uuid,'ATTACHMENT',
                %s,'application/octet-stream',%s,%s,'2026-02-02T00:00:00Z')
    """, (UUID(int=seq), UUID(int=parent or seq), UUID(int=parent) if parent else None,
          2 if parent else 1, owner, '파일\n\t\\N-'+str(seq), body, len(body)))


def attachment(db, seq, body):
    db.execute("""
        INSERT INTO chat_attachments(file_id, friend_message_id, file_name, content_type, payload)
        SELECT %s, id, '파일.zip', 'application/octet-stream', %s
        FROM friend_chat_messages WHERE body=repeat('글',10)||lpad(%s::text,10,'0')
    """, (UUID(int=seq+10000), body, seq))


def team_data(a, body):
    a.execute("""
        INSERT INTO teams(id,name) VALUES (md5('team')::uuid, '합성');
        INSERT INTO memberships(id,team_id,account_id,role,joined_at)
        VALUES (md5('member')::uuid,md5('team')::uuid,md5('v4-user0')::uuid,'LEADER',now());
        INSERT INTO meetings(id,team_id,title,status)
        VALUES (md5('meeting')::uuid,md5('team')::uuid,'합성 회의','UNSCHEDULED');
        INSERT INTO team_chat_messages(id,team_id,author_membership_id,body,created_at)
        VALUES (md5('team-msg')::uuid,md5('team')::uuid,md5('member')::uuid,'팀',now());
        INSERT INTO meeting_chat_messages(id,team_id,meeting_id,author_membership_id,body,created_at)
        VALUES (md5('meeting-msg')::uuid,md5('team')::uuid,md5('meeting')::uuid,md5('member')::uuid,'회의',now());
    """, prepare=False)
    a.execute("""
        INSERT INTO file_assets(id,root_id,version,owner_id,team_id,meeting_id,kind,
                                name,content_type,content,size,created_at)
        VALUES (md5('team-file')::uuid,md5('team-file')::uuid,1,md5('v4-user0')::uuid,
                md5('team')::uuid,md5('meeting')::uuid,'ATTACHMENT',
                '팀 파일','application/octet-stream',%s,%s,now())
    """, (body,len(body)))


def restored_scopes(db, _parent):
    # Test restored membership and visibility data independently of web authentication.
    scopes = db.execute("""
        SELECT count(*) FILTER(WHERE f.team_id IS NULL AND f.revoked_at IS NOT NULL),
               count(*) FILTER(WHERE f.team_id IS NULL AND f.revoked_at IS NULL),
               count(*) FILTER(WHERE EXISTS(SELECT FROM shareroom_pilot.visible_team_files v WHERE v.id=f.id)),
               (SELECT count(*) FROM shareroom_pilot.chat_attachments WHERE byte_count=102400),
               (SELECT count(*) FROM shareroom_pilot.memberships WHERE team_id=md5('team')::uuid AND revoked_at IS NULL)
        FROM shareroom_pilot.file_assets f
    """).fetchone()
    check(scopes == (2, 2, 1, 5, 1), 'restored scope')
    return dict(revoked=scopes[0], private=scopes[1], visibleTeam=scopes[2],
                chatGenerated=scopes[3], activeMembers=scopes[4])


def team_targets(a):
    # All three uploads share a body. Only the preparation belongs to a meeting.
    a.execute("""
        INSERT INTO preparations(id,team_id,meeting_id,title,assignee_membership_id,due_kind,position)
        VALUES (md5('prep')::uuid,md5('team')::uuid,md5('meeting')::uuid,'발표',
                md5('member')::uuid,'MEETING_START',0);
        INSERT INTO team_goals(id,team_id,owner_id,title,notes,state,updated_at)
        VALUES (md5('goal')::uuid,md5('team')::uuid,md5('member')::uuid,'목표','','DOING',now());
        INSERT INTO file_assets(id,root_id,version,owner_id,team_id,meeting_id,kind,name,content_type,
                                content,size,created_at,preparation_id,goal_id)
        SELECT md5(label)::uuid,md5(label)::uuid,1,md5('v4-user0')::uuid,md5('team')::uuid,
               CASE WHEN label='prep-file' THEN md5('meeting')::uuid END,
               'ATTACHMENT',label,'text/plain',repeat('x',16384)::bytea,16384,now(),
               CASE WHEN label='prep-file' THEN md5('prep')::uuid END,
               CASE WHEN label='goal-file' THEN md5('goal')::uuid END
        FROM (VALUES ('shared-file'),('prep-file'),('goal-file')) AS files(label);
        INSERT INTO meeting_file_versions(team_id,meeting_id,file_id)
        VALUES (md5('team')::uuid,md5('meeting')::uuid,md5('prep-file')::uuid);
    """, prepare=False)


def restored_targets(db, _parent):
    matched = db.execute("""
        SELECT count(*)
        FROM shareroom_pilot.visible_team_files f
        LEFT JOIN shareroom_pilot.meeting_file_versions link ON link.file_id=f.id
        WHERE f.team_id=md5('team')::uuid AND f.content=repeat('x',16384)::bytea
          AND ((f.id=md5('shared-file')::uuid AND f.meeting_id IS NULL AND link.file_id IS NULL
                AND f.preparation_id IS NULL AND f.goal_id IS NULL)
            OR (f.id=md5('prep-file')::uuid AND f.meeting_id=md5('meeting')::uuid AND link.meeting_id=f.meeting_id
                AND f.preparation_id=md5('prep')::uuid AND f.goal_id IS NULL)
            OR (f.id=md5('goal-file')::uuid AND f.meeting_id IS NULL AND link.file_id IS NULL
                AND f.preparation_id IS NULL AND f.goal_id=md5('goal')::uuid))
    """).fetchone()[0]
    check(matched == 3, 'restored task references')
    return dict(teamTargets=matched)


def compare(capture, table):
    meta, rows = capture.receipt()
    check(table in ('file_assets', 'chat_attachments'), 'table')
    with cipher_sync.transaction(capture.a, read=True):
        with capture.a.cursor().copy('COPY shareroom_pilot.' + table + ' TO STDOUT') as stream:
            expected = b''.join(stream)
    check(sorted(expected.split(b'\n')) == sorted(rows[table].split(b'\n')), 'copy-' + table)
    return meta


def minute(action, expected=None):
    result = action.save(error=expected)
    check(0 < result['totalBytes'] <= result['chargedBytes'], 'wire-bounds')
    return result


def reject_schema(action, wrong_schema):
    try:
        cloud_restore.read_cloud(action.b, dict(action.keys, schema=wrong_schema))
    except archive.Refused as error:
        check(str(error) == 'schema', 'unexpected rejection')
    else:
        raise AssertionError('restored a receipt under the wrong schema')


def scale(binaries, deno, parent):
    """25 owners in first image; 75 spaced uploads and two blocked bursts."""
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        prepare(a)
        post(a, 0, 1, 0)
        action = Capture(a, b, cfg, deno)
        action.keys['fileBodies'] = True
        b.execute("UPDATE sr_cloud.state SET budget=%s", (DAY,))
        out = {}
        ticks = []
        for i in range(100):
            body = random.Random(4500+i).randbytes(BODY)
            # Each author adds a unique incompressible 100 KiB body twice.
            # This is a DB-level storage experiment, not an app upload test.
            with a.transaction():
                asset(a, 10*i+1, body, i)
                asset(a, 10*i+2, body, i, parent=10*i+1)
            if i < 24:
                continue
            tick = minute(action)
            ticks.append(tick)
            if i+1 not in (25, 50, 100):
                continue
            meta = compare(action, 'file_assets')
            issued = sum(t['chargedBytes'] for t in ticks)
            stored = meta['files']['file_assets'][1]
            check(issued == b.execute('SELECT used FROM sr_cloud.state').fetchone()[0] <= DAY, 'daily')
            check((i+1)*BODY < stored < (i+2)*BODY, 'deduplicated')
            out[str(i+1)] = dict(runs=len(ticks), originalBytes=(i+1)*2*BODY,
                encryptedBytes=stored, copyBytes=meta['sizes']['file_assets'],
                chargedBytes=issued, sourceBytes=sum(t['sourceBytes'] for t in ticks),
                totalBytes=sum(t['totalBytes'] for t in ticks), last=tick)
            print('V5_OWNERS',i+1,json.dumps(out[str(i+1)]),flush=True)
        out['replay'] = cloud_lab.replay(action.receipt(),binaries,parent)
        for i in range(100):
            body = random.Random(7800+i).randbytes(BODY)
            asset(a, 3000+i, body, i)
            if i+1 in (50,100):
                out['burst'+str(i+1)] = minute(action, {'transfer'})
                meta = cloud_restore.read_cloud(b,action.keys)[0]
                check(meta['files']['file_assets'][1] == stored, 'atomic burst')
        return out


def exercise(binaries, deno, parent):
    body = random.Random(48).randbytes(BODY)
    with cloud_lab.lab(binaries, parent, version=48) as (a, b, cfg):
        prepare(a)
        post(a, 0, 1, 0)
        asset(a, 1, body)
        action = Capture(a, b, cfg, deno)
        del action.keys['schema']  # Existing V48 configuration and receipt carry no schema field.
        action.keys['fileBodies'] = True
        minute(action)
        legacy = compare(action, 'file_assets')
        check(legacy['v'] == 5 and 'schema' not in legacy, 'legacy file schema')
        reject_schema(action, 49)
        legacy_replay = cloud_lab.replay(action.receipt(), binaries, parent)
        # A real in-place migration must not turn the last V48 copy into a V49 chain.
        old_keys = action.keys.copy()
        migration, = cloud_lab.MIGRATIONS.glob('V49__*.sql')
        with a.transaction():
            a.execute(migration.read_text(encoding='utf-8'), prepare=False)
            a.execute("INSERT INTO flyway_schema_history VALUES ('49',true)")
        action.save(error={'source'})
        with cipher_sync.transaction(a, read=True):
            action.keys.update(schema=49, shape=cipher_sync.catalog(a, 49),
                               history=cipher_sync.fingerprint(a)['flyway_schema_history'])
        action.save(error={'schema'})
        check(cloud_restore.read_cloud(b, old_keys)[0] == legacy, 'V48 preserved after source upgrade')
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        b.execute("UPDATE sr_cloud.state SET budget=%s", (DAY,))
        prepare(a)
        action = Capture(a, b, cfg, deno)
        out = {'legacyV48': legacy_replay, 'v2': action.save(segments=False)}
        check(action.receipt()[0]['v'] == 2, 'legacy')
        post(a, 0, 101, 0)
        out['v4'] = minute(action)
        asset(a, 1, body)
        out['single'] = minute(action)
        check(compare(action, 'file_assets')['v'] == 4, 'ordinary')
        asset(a, 2, body, parent=1)
        out['legacyTwo100K'] = minute(action, {'transfer'})
        action.keys['fileBodies'] = True
        out['upgrade'] = minute(action)
        receipt = compare(action, 'file_assets')
        check(receipt['v'] == 5 and BODY < receipt['files']['file_assets'][1] < BODY+4096, 'shared bytes')
        asset(a, 3, body)
        out['sameOwner'] = minute(action)
        check(out['sameOwner']['sourceBytes'] < BODY//2, 'body was reread')
        asset(a, 4, body, owner=1)
        out['otherOwner'] = minute(action)
        check(out['otherOwner']['sourceBytes'] > BODY, 'owner boundary')
        a.execute("UPDATE file_assets SET revoked_at='2026-02-03' WHERE root_id=%s", (UUID(int=1),))
        out['revoked'] = minute(action)
        check(out['revoked']['sourceBytes'] < BODY//2, 'revocation reread')
        attachment(a, 0, body)
        out['chat'] = minute(action)
        attachment(a, 100, body)
        out['chatReplay'] = minute(action)
        check(out['chatReplay']['sourceBytes'] < BODY//2, 'chat repeated')
        attachment(a, 1, body)
        out['otherAuthor'] = minute(action)
        check(out['otherAuthor']['sourceBytes'] > BODY, 'author boundary')
        team_data(a,body)
        out['teamAsset'] = minute(action)
        for room in ('team','meeting'):
            a.execute(f"""
                INSERT INTO chat_attachments(file_id,{room}_message_id,file_name,content_type,payload)
                VALUES (gen_random_uuid(),md5('{room}-msg')::uuid,'첨부','application/octet-stream',%s)
            """, (body,))
            out[room] = minute(action)
            check(out[room]['sourceBytes'] > BODY, 'room boundary')
        check(out['teamAsset']['sourceBytes'] > BODY, 'team boundary')
        compare(action, 'chat_attachments')
        compare(action, 'file_assets')
        out['replay'] = cloud_lab.replay(action.receipt(), binaries, parent, service=restored_scopes)
        a.execute('DELETE FROM team_chat_messages')
        a.execute('DELETE FROM meeting_chat_messages')
        a.execute("DELETE FROM file_assets WHERE owner_id=md5('v4-user0')::uuid")
        a.execute("DELETE FROM friend_chat_messages WHERE friendship_id=md5('v4-room0')::uuid")
        action.keys['fileBodies'] = False
        out['downgrade'] = minute(action, {'integrity'})
        action.keys['fileBodies'] = True
        out['deleted'] = minute(action)
        after = compare(action, 'file_assets')
        check('chat_attachments' not in after['files'] and
              BODY < after['files']['file_assets'][1] < BODY+4096, 'cascade')
        compare(action, 'chat_attachments')
        asset(a, 5, b'X' * BODY, owner=1)
        out['compressible'] = minute(action)
        check(compare(action, 'file_assets')['files']['file_assets'][1] < BODY+4096, 'compressed length')
        with a.transaction():
            for i in range(100):
                asset(a, 500+i, body, owner=1)
        out['sameOwner100'] = minute(action)
        check(out['sameOwner100']['sourceBytes'] < BODY, '100 references')
        check(compare(action, 'file_assets')['files']['file_assets'][1] < BODY+16384, '100 references size')
        previous = action.receipt()
        asset(a, 6, b'c' * 131072, owner=1)
        out['limit'] = minute(action, {'transfer'})
        check(cloud_restore.read_cloud(b, action.keys)[1] == previous[1], 'last good')
        a.execute("""
            INSERT INTO ai_jobs(id,owner_id,kind,status) VALUES
            (gen_random_uuid(),md5('v4-user1')::uuid,'PERSONAL_PLAN','CANCELED')
        """)
        out['aiLimit'] = minute(action, {'transfer'})
        check(cloud_restore.read_cloud(b, action.keys)[1] == previous[1], 'no AI spill')
        a.execute('DELETE FROM file_assets')
        out['empty'] = minute(action)
        check(compare(action, 'file_assets')['v'] == 4, 'empty format')
        out['afterErasure'] = cloud_lab.replay(action.receipt(), binaries, parent)
        # 12 KiB stays on the existing small-file path. With an AI job in
        # the same tick, twelve new rows still exceed 256 KiB of COPY hex.
        empty = action.receipt()
        with a.transaction():
            a.execute("UPDATE ai_jobs SET status='FAILED'")
            for i in range(12):
                asset(a, 700+i, bytes([i])*12288)
        out['smallAiLimit'] = minute(action, {'transfer'})
        check(cloud_restore.read_cloud(b, action.keys)[1] == empty[1], 'small file AI spill')
        a.execute('DELETE FROM file_assets')
        team_targets(a)
        for version in (4, 5):
            action.keys['fileBodies'] = version == 5
            if version == 5:
                a.execute("UPDATE file_assets SET name='제출' WHERE id=md5('prep-file')::uuid")
            minute(action)
            meta = compare(action, 'file_assets')
            check(meta['schema'] == 49 and meta['v'] == version, 'task file schema')
            out[f'targetsV{version}'] = cloud_lab.replay(action.receipt(), binaries, parent, service=restored_targets)
        reject_schema(action, 48)
        asset(a, 7, body)
        minute(action)
        b.execute("""UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                     WHERE name='file_assets'""")
        out['tamper'] = minute(action, {'integrity'})
        try:
            cloud_restore.read_cloud(b,action.keys)
        except archive.Refused:
            out['tamperedRestoreRejected'] = True
        else:
            raise AssertionError('tampered receipt restored')
        return out


if __name__ == '__main__':
    if len(sys.argv) not in (3,4) or (len(sys.argv) == 4 and sys.argv[3] != '--scale'):
        sys.exit('usage: test_cloud_files.py PG_BIN DENO [--scale]')
    scenario = scale if len(sys.argv) == 4 else exercise
    with tempfile.TemporaryDirectory() as home:
        print('CLOUD_FILES', json.dumps(scenario(sys.argv[1], sys.argv[2], home)), flush=True)
