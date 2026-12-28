"""Isolated V52 owner goals + 4,097 study intervals, shared by cloud and PC replay."""
import json
import os
import sys
import tempfile

import cipher_sync as sync
import cloud_lab
import cloud_restore
import pg_meter
import sync_lab
from test_cloud_segments import Capture, check
from test_cloud_study import refused
from test_pc_study import client, grow, refusal, seed


def populate(db):
    seed(db)
    grow(db, 0, 4096)
    db.execute("""
        INSERT INTO personal_tasks(id,owner_id,title,planned_date)
        SELECT md5('extra'||n||':'||k)::uuid,md5('u'||n)::uuid,'synthetic-'||k,'2026-01-01'
        FROM generate_series(0,49) n CROSS JOIN generate_series(1,5) k;
        INSERT INTO study_goals(account_id,version,daily,plan_date,minutes)
        SELECT owner_id,1,180,'2026-01-01',jsonb_object_agg(id,30)
        FROM personal_tasks WHERE owner_id IN (SELECT md5('u'||n)::uuid FROM generate_series(0,49) n)
        GROUP BY owner_id;
        """, prepare=False)


def edit(db):
    db.execute("""
        UPDATE study_goals SET daily=211, version=2,
          minutes=jsonb_build_object(md5('p0')::uuid,41, md5('extra0:1')::uuid,70)
          WHERE account_id=md5('u0')::uuid;
        UPDATE study_goals SET daily=210, version=2, minutes='{}'
          WHERE account_id=md5('u1')::uuid;
        """, prepare=False)


def restored(db, _folder):
    with db.transaction(force_rollback=True):
        db.execute('SET LOCAL search_path=shareroom_pilot')
        check(db.execute("""
            SELECT (SELECT count(*) FROM study_intervals i JOIN personal_tasks t
                      ON i.task_id=t.id AND t.owner_id=i.account_id),
                   (SELECT count(*) FROM study_goals),
                   (SELECT count(*) FROM study_goals WHERE account_id=md5('u0')::uuid
                    AND plan_date='2026-01-01' AND version=2 AND daily=211
                    AND minutes=jsonb_build_object(md5('p0')::uuid,41, md5('extra0:1')::uuid,70)),
                   (SELECT count(*) FROM study_goals WHERE account_id=md5('u1')::uuid
                    AND version=2 AND daily=210 AND minutes='{}'),
                   (SELECT count(*) FROM study_goals g, jsonb_each_text(g.minutes) entry
                      JOIN personal_tasks t ON t.id=entry.key::uuid WHERE t.owner_id=g.account_id)
        """).fetchone() == (4097, 50, 1, 1, 290), 'goals, allocations or task links')
        db.execute("UPDATE accounts SET deleted_at=now() WHERE id=md5('u0')::uuid")
        check(db.execute("""SELECT count(*),bool_and(account_id<>md5('u0')::uuid)
                            FROM study_goals""").fetchone() == (49, True), 'account erasure')
    return dict(goals=50, allocations=290, linkedIntervals=4097, manual=True, edited=True, erasure=True)


def exercise(binaries, deno, parent):
    with cloud_lab.lab(binaries, parent, version=52) as (a, b, cfg):
        populate(a)
        action = Capture(a,b,cfg,deno)
        key, pin = os.urandom(32), None
        conn = dict(source=cloud_lab._client(a, 'sr_archive'), target=cloud_lab._client(b, 'sr_cipher_sync'))
        result = {}

        def save(name, expected):
            nonlocal pin
            samples = result[name] = dict(cloud=action.save())
            receipt = action.receipt()
            with pg_meter.measure(a,b,conn,True) as (link,reading), sync_lab._without_pg_env():
                with client(link['source'], 'sr_archive') as src, client(link['target'], 'sr_cipher_sync') as dest:
                    stats = sync.capture(src,dest,key,pin,6291456 if pin is None else 262144,
                                         schema=52,reserve_copy=lambda n: 6291456 if pin is None else 262144)
            pin = stats['head']
            samples['pc'] = dict(copyBytes=stats['copyBytes'], totalBytes=reading['totalBytes'],
                                 accounted=65536+stats['clearBytes'])
            check(reading['totalBytes'] <= 65536+stats['clearBytes'], 'PC reserve')
            check(samples['cloud']['changed']==stats['changed']==expected, 'change count')
            with sync_lab._without_pg_env(), client(conn['target'], 'sr_cipher_sync') as dest:
                pc = sync.retrieve(dest, key, pin, schema=52)
            check('study_intervals' in receipt[0]['segments'] and pc[0].get('study'), 'study split')
            if pc[1]['write_requests']:
                check(pc[0]['v']==3 and 'write_requests' in pc[0]['series'], 'goal request split')
            else:
                check(pc[0]['v']==2 and 'series' not in pc[0], 'study-only split')
            check(receipt[0]['data']==pc[0]['data'] and receipt[0]['seq']==pc[0]['seq'], 'PC contents')
            return receipt, pc

        save('initial', 125)
        grow(a, 4096, 4097)
        save('append4097', 1)
        edit(a)
        receipt, pc = save('editGoals', 1)
        save('idle', 0)
        a.execute("""
            WITH edited AS (
                UPDATE study_goals SET version=version+1, daily=240
                    WHERE account_id=md5('u2')::uuid RETURNING account_id
            )
            INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
            SELECT account_id,'changeStudyGoal',gen_random_uuid(),sha256(uuid_send(account_id)),
                jsonb_build_array(account_id) FROM edited
            """)
        save('editWithRequest', 2)
        refused(lambda: cloud_restore.read_cloud(b, dict(action.keys, schema=51)))
        with sync_lab._without_pg_env(), client(conn['target'], 'sr_cipher_sync') as dest:
            refused(lambda: sync.retrieve(dest, key, pin, schema=51))
        a.execute("UPDATE accounts SET deleted_at=now() WHERE id=md5('u49')::uuid")
        after, pc_after = save('eraseGoal', 2)
        check(all(s[1]['study_goals'].count(b'\n')==49 for s in (after,pc_after)), 'deleted account')
        # Commit corruption only inside the isolated standby. Refuse specifically
        # for the changed bytes, not for a nested read or the admin login.
        b.execute("""UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                      WHERE name='study_goals'""")
        refusal(lambda: cloud_restore.read_cloud(b, action.keys), 'integrity')
        b.execute("""UPDATE sr_cipher.parts SET payload=set_byte(payload,0,255-get_byte(payload,0))
                      WHERE name='study_goals'""")
        with sync_lab._without_pg_env(), client(conn['target'], 'sr_cipher_sync') as dest:
            refusal(lambda: sync.retrieve(dest, key, pin, schema=52), 'inventory')
    result['cloudRestore'] = cloud_lab.replay(receipt,binaries,parent,service=restored)
    result['pcRestore'] = cloud_lab.replay(pc,binaries,parent,service=restored)
    return result


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as work:
        print('V52_GOALS', json.dumps(exercise(sys.argv[1],sys.argv[2],work)))
