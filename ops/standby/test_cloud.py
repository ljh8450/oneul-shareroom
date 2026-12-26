"""Loopback only, V49 migration fixture. No cloud profiles or external services in tests."""
from pathlib import Path
from uuid import UUID
import hashlib
import sys
import time
import secrets
import hmac
import json
import os
import subprocess
import tempfile

import cloud_lab
import cipher_sync
import cloud_restore
import pg_meter
import archive


def check(ok, problem):
    if not ok:
        raise AssertionError(problem)


def generated_fixture(db):
    # Use the lab's account and real FK chains. No worker can claim this job.
    with db.transaction():
        db.execute("""
            SET LOCAL search_path=shareroom_pilot;
            DO $fixture$
            DECLARE
                actor uuid := '00000000-0000-4000-8000-000000000001';
                team uuid := gen_random_uuid();
                member_id uuid := gen_random_uuid();
                message_id uuid := gen_random_uuid();
                meeting uuid := gen_random_uuid();
                preference uuid := gen_random_uuid();
                subscription uuid := gen_random_uuid();
            BEGIN
                INSERT INTO teams(id,name) VALUES (team,'Synthetic');
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                    VALUES (member_id,team,actor,'LEADER',now());
                INSERT INTO team_chat_messages(id,team_id,author_membership_id,body,created_at)
                    VALUES (message_id,team,member_id,'Synthetic attachment',now());
                INSERT INTO chat_attachments(file_id,team_message_id,file_name,content_type,payload)
                    VALUES (gen_random_uuid(),message_id,'자료'||chr(9)||'1.bin',
                            'application/octet-stream',decode('00090a0d5cff','hex'));
                INSERT INTO meetings(id,team_id,title,status,starts_at)
                    VALUES (meeting,team,'Synthetic meeting','SCHEDULED',now()+interval '1 day');
                INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,
                                               registered_session_id,revoked_at)
                    VALUES (subscription,actor,'https://push.invalid/test',
                            sha256(convert_to('https://push.invalid/test','UTF8')),
                            'synthetic','synthetic',gen_random_uuid(),now());
                INSERT INTO reminder_preferences(id,team_id,meeting_id,membership_id,account_id,updated_at)
                    VALUES (preference,team,meeting,member_id,actor,now());
                INSERT INTO reminder_jobs(id,preference_id,meeting_id,account_id,schedule_revision,
                                          subscription_id,due_at,retry_after,status,attempt_count,last_error_code)
                    VALUES (gen_random_uuid(),preference,meeting,actor,1,subscription,now(),
                            now()+interval '1 minute','CANCELED',1,'TEST');
            END
            $fixture$;
        """,prepare=False)
        check(db.execute('SELECT byte_count FROM chat_attachments').fetchall()==[(6,)],'byte_count')
        check(db.execute('SELECT ready_at=retry_after AND ready_at>due_at FROM reminder_jobs')
              .fetchall()==[(True,)],'ready_at')


def check_generated_copy(db,rows):
    with cipher_sync.transaction(db,read=True):
        for name,width in [('chat_attachments',8),('reminder_jobs',15)]:
            # PostgreSQL COPY table omits stored generated columns, including
            # the interior ready_at field. A nonempty native row is the oracle.
            with db.cursor().copy('COPY shareroom_pilot.'+name+' TO STDOUT') as stream:
                native=b''.join(stream)
            check(native and native==rows[name] and native.count(b'\t')==width-2,
                  'generated column COPY '+name)
            for count in (width-1,width+1):
                try:
                    cloud_restore.copy_input(name,b'\t'.join([b'x']*count)+b'\n')
                except archive.Refused:
                    continue
                raise AssertionError('accepted malformed COPY width '+name)


def test(binaries, deno, parent, service=None):
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        print('CLOUD_LAB_READY',flush=True)
        import test_cloud_cron
        print('CLOUD_CRON_CHECK',json.dumps(test_cloud_cron.test(b)),flush=True)
        keys=dict(encryption=secrets.token_hex(32),pin=secrets.token_hex(32),schema=cfg['schema'])
        with cipher_sync.transaction(a,read=True):
            keys.update(shape=cipher_sync.catalog(a, keys['schema']),history=cipher_sync.fingerprint(a)['flyway_schema_history'])
        secret=secrets.token_hex(32)
        stamps={}
        measured=[]
        cfg.update(keys=keys,secret=secret,tables=cipher_sync.TABLES,sequences=cipher_sync.SEQUENCES)
        def call(n, previous=False):
            # Reuse the exact signed time only for deliberate replays. Allow a slow
            # lab restore between calls without aging the remaining proofs.
            metered = 1 <= n <= 6 and n not in stamps
            stamp=stamps.setdefault(n,max(int(time.time())-1,max(stamps.values(),default=0)+1))
            request=dict(cfg,stamp=stamp,mac=hmac.new(secret.encode(),f'oneul-cloud-v1|{stamp}'.encode(),'sha256').hexdigest())
            request['previousWindow']=previous
            env={k:v for k,v in os.environ.items() if k.upper() in ('PATH','SYSTEMROOT','WINDIR','DENO_DIR','TMP','TEMP','HOME','USERPROFILE','LOCALAPPDATA','APPDATA')}
            env['DENO_NO_UPDATE_CHECK']='1'
            with pg_meter.measure(a,b,request,metered) as (routed,receipt):
                ports=','.join('127.0.0.1:'+str(routed[side]['port']) for side in ('source','target'))
                result=subprocess.run([str(deno),'run','--no-config','--node-modules-dir=none','--cached-only','--no-prompt',
                    '--allow-env',  # explicit clean env above; no caller PG or cloud configuration
                    '--allow-net='+ports,str(Path(__file__).with_name('cloud_test.mjs'))],
                    env=env,input=json.dumps(routed).encode(),capture_output=True,timeout=55)
            if result.returncode:
                import re
                details=re.findall(rb'(?:Requires (?:env|read|net) access to [a-zA-Z_"]+|NotCapable|SyntaxError|Module not found|[A-Za-z]+Error|cloud_test.mjs:[0-9]+)',result.stderr)
                raise RuntimeError(('deno',details[:4]))
            parsed=json.loads(result.stdout)
            if 'code' in parsed or parsed.get('error')=='driver':
                raise AssertionError((n,parsed))
            if receipt is not None and parsed.get('runs') == n:
                check(min(receipt.values()) > 0, 'incomplete byte meter')
                measured.append(dict(run=n, **receipt))
            return parsed

        def state():
            return b.execute('SELECT runs,snapshot,pin FROM sr_cloud.state').fetchone()

        def inventory():
            return dict(b.execute('SELECT name,sha256(payload) FROM sr_cloud.parts',binary=True))

        def ai_piece(job):
            return f'ai_jobs_{hashlib.sha256(job.bytes).digest()[0] % 64:02d}'

        def check_ai_delta(before,job):
            after=inventory()
            check(before.keys()==after.keys() and
                  {n for n in after if after[n]!=before[n]}=={'_head',ai_piece(job)},'AI delta scope')
            return after

        generated_fixture(a)
        # The 448 KiB row has its own bucket. Jobs 3 and 5 share a different
        # bucket, so deleting just one must preserve the other on restore.
        large,removed=UUID(int=9),UUID(int=3)
        a.execute("""
            INSERT INTO shareroom_pilot.ai_jobs(id,owner_id,kind,input,status)
            SELECT lpad(to_hex(n),32,'0')::uuid, '00000000-0000-4000-8000-000000000001',
                   'PERSONAL_TASK', jsonb_build_object('text',
                       repeat('a',1024*CASE WHEN n=9 THEN 448 ELSE 128 END)), 'CANCELED'
            FROM generate_series(1,14) AS jobs(n)
        """)
        check(a.execute("""SELECT count(*)=14 AND sum(octet_length(input::text))>1572864
                                  AND max(octet_length(input::text))>409600
                           FROM shareroom_pilot.ai_jobs""").fetchone()==(True,),'AI fixture size')
        check(call(1)==dict(runs=1,changed=117),'initial')
        check(call(1).get('error')=='replay','duplicate')
        check(call(2)==dict(runs=2,changed=0),'pulse')
        with a.transaction():
            a.execute("""UPDATE shareroom_pilot.personal_tasks
                SET title=chr(65279)||'새로운 업무'||chr(9)||chr(10)||chr(13)||chr(8)||
                          chr(11)||chr(12)||chr(92)||'N'""")
            a.execute("SELECT setval('shareroom_pilot.team_notice_generation',9007199254740993,true)")
        check(call(3)==dict(runs=3,changed=1),'update')
        mt,rows=cloud_restore.read_cloud(b,keys)
        small_copy_bytes = len(rows['personal_tasks'])
        check(mt['seq']['team_notice_generation']==[9007199254740993,True],'int64')
        check('새로운 업무'.encode() in rows['personal_tasks'],'utf8')
        with cipher_sync.transaction(a,read=True):
            with a.cursor().copy('COPY shareroom_pilot.personal_tasks TO STDOUT') as stream:
                check(b''.join(stream)==rows['personal_tasks'],'COPY text escaping')
        before=inventory()
        check({n for n in before if n.startswith('ai_jobs_')}==
              {f'ai_jobs_{i:02d}' for i in range(64)},'AI inventory')
        check(a.execute("""UPDATE shareroom_pilot.ai_jobs
                           SET input=jsonb_build_object('text',repeat('b',448*1024))
                           WHERE id=%s""",(large,)).rowcount==1,'AI source update')
        check(call(4)==dict(runs=4,changed=1),'AI update')
        before=check_ai_delta(before,large)
        mt,rows=cloud_restore.read_cloud(b,keys,round(mt['at']*1000))
        check(b'b'*(448*1024) in rows['ai_jobs'],'AI large row')
        check_generated_copy(a,rows)
        result = cloud_lab.replay((mt,rows), binaries, parent, service=service)
        print('CLOUD_REPLAY', json.dumps(result), flush=True)
        check(a.execute('DELETE FROM shareroom_pilot.ai_jobs WHERE id=%s',(removed,)).rowcount==1,
              'AI source delete')
        check(call(5)==dict(runs=5,changed=1),'AI delete')
        check_ai_delta(before,removed)
        a.execute('DELETE FROM shareroom_pilot.personal_tasks')
        check(call(6)==dict(runs=6,changed=1),'delete')
        check([entry['run'] for entry in measured] == list(range(1,7)), 'meter runs')
        print('CLOUD_METER',json.dumps(measured),flush=True)
        import test_cloud_cost
        print('CLOUD_DAY',json.dumps(test_cloud_cost.exercise(measured,small_copy_bytes)),flush=True)
        meta,rows=cloud_restore.read_cloud(b,keys,round(mt['at']*1000))
        check(rows['personal_tasks']==b'','empty')
        with cipher_sync.transaction(a,read=True):
            check(meta['data']==cipher_sync.fingerprint(a) and meta['shape']==cipher_sync.catalog(a, keys['schema'])
                  and meta['seq']==cipher_sync.sequences(a),'source')
            for name in cipher_sync.TABLES:
                with a.cursor().copy('COPY shareroom_pilot.'+name+' TO STDOUT') as stream:
                    source=b''.join(stream)
                    if name=='ai_jobs':
                        # COPY text escapes embedded newlines. Preserve multiplicity
                        # and the terminal newline while ignoring only bucket order.
                        check(sorted(source.split(b'\n'))==sorted(rows[name].split(b'\n')),
                              'AI partition round trip')
                    else:
                        check(source==rows[name],'binary round trip')
        # Change only a sequence. A metadata-only tick needs no table reservation.
        def room(n):
            b.execute('UPDATE sr_cloud.state SET budget=used+%s',(n,))
        def balance():
            return b.execute('SELECT budget-used FROM sr_cloud.state').fetchone()[0]
        def short(attempt, limit, retained):
            checkpoint = state(), inventory()
            room(limit-1)
            check(call(attempt).get('error')=='budget' and checkpoint==(state(),inventory())
                  and balance()==limit-1-retained, 'short reservation '+str(attempt))
        full = 16*1024 + 96*1024
        a.execute("SELECT nextval('shareroom_pilot.team_notice_generation')")
        short(13,full,16384)
        room(full)
        check(call(14)==dict(runs=7,changed=0) and 0 < balance() < full-16384,'metadata exact')
        new_meta,_=cloud_restore.read_cloud(b,keys,round(meta['at']*1000))
        check(new_meta['seq']['team_notice_generation']==[9007199254740994,True] and
              new_meta['parts']==meta['parts'], 'sequence only')
        a.execute("UPDATE shareroom_pilot.team_chat_messages SET body='Budget boundary'")
        short(15,full+262144,full)
        room(full+262144)
        check(call(16)==dict(runs=8,changed=1) and balance()>262144,'regular exact')
        a.execute("""UPDATE shareroom_pilot.ai_jobs
                     SET input=jsonb_build_object('text',repeat('d',448*1024))
                     WHERE id=%s""",(large,))
        short(17,full+1048576,full)
        room(full+1048576)
        check(call(18)==dict(runs=9,changed=1) and 0<balance()<1048576,'ai exact')
        last,final_rows=cloud_restore.read_cloud(b,keys,round(new_meta['at']*1000))
        with cipher_sync.transaction(a,read=True):
            check(last['data']==cipher_sync.fingerprint(a) and last['seq']==cipher_sync.sequences(a)
                  and b'Budget boundary' in final_rows['team_chat_messages']
                  and b'd'*(448*1024) in final_rows['ai_jobs'],'reservation recovery')
        room(32*1024*1024)
        previous = state(), inventory()
        check(call(19,previous=True).get('error')=='superseded' and
              (state(),inventory())==previous and balance()==32*1024*1024-16384,'expired receipt')
        # The COPY text alone fits. DataRow protocol envelopes would exceed
        # the reservation. Reject before the remote row fetch, then retry.
        a.execute("""INSERT INTO shareroom_pilot.service_active_totals
                     SELECT date '2100-01-01'+n,0 FROM generate_series(1,14000) g(n)""")
        check(call(20,previous=True).get('error')=='budget' and (state(),inventory())==previous
              and balance()==32*1024*1024-32768, 'old reservation cannot debit a fresh window')
        check(call(21).get('error')=='transfer' and (state(),inventory())==previous and
              balance()==32*1024*1024-32768-full-262144,'row framing')
        a.execute("DELETE FROM shareroom_pilot.service_active_totals WHERE activity_day>date '2100-01-01'")
        check(call(22)==dict(runs=10,changed=0),'post refusal')
        room(32*1024*1024)
        print('CLOUD_RESERVE',json.dumps(dict(short=3, exact=3, sequenceOnly=True,
              previousIntact=True, recovery=True, staleWindow=2, denseRows=14000)),flush=True)
        stable=state()
        keep=keys['encryption']
        keys['encryption']=secrets.token_hex(32)
        check(call(7).get('error')=='integrity' and stable==state(),'key mismatch on unchanged tick')
        keys['encryption']=keep
        a.execute('ALTER TABLE shareroom_pilot.accounts ADD COLUMN drift int')
        check(call(8).get('error')=='schema' and stable==state(),'drift')
        a.execute('ALTER TABLE shareroom_pilot.accounts DROP COLUMN drift')
        before=inventory()
        check(a.execute("""UPDATE shareroom_pilot.ai_jobs
                           SET input=jsonb_build_object('text',repeat('c',1048577))
                           WHERE id=%s""",(large,)).rowcount==1,'AI oversize fixture')
        check(call(9).get('error')=='transfer' and stable==state() and before==inventory(),
              'AI oversize snapshot preservation')
        check(balance()==32*1024*1024-2*16384-full-1048576, 'no failed reservation refund')
        b.execute("UPDATE sr_cloud.parts SET payload='x' WHERE name='accounts'")
        check(call(10).get('error')=='integrity' and stable==state(),'tamper')
        try:
            cloud_restore.read_cloud(b,keys)
        except archive.Refused:
            pass
        else:
            raise AssertionError('restore')
        b.execute('UPDATE sr_cloud.state SET budget=used')
        check(call(11).get('error')=='budget' and stable==state(),'budget')
        b.execute('UPDATE sr_cloud.state SET active=false')
        check(call(12).get('error')=='paused' and stable==state(),'stopped')
        print('CLOUD_SYNC_CHECK',json.dumps(dict(initial=117,unchanged=0,modified=1,deleted=1,seq=13,
              authenticated=True,staleRejected=True,duplicateRejected=True,tamperRejected=True,budgetRejected=True,
              unchangedWrongKeyRejected=True,copyRoundTrip=True,generatedColumns=2,
              aiPartitions=64,aiSinglePieceUpdate=True,aiSinglePieceDelete=True,
              aiPartitionReplay=True,aiOversizeRejected=True,aiSnapshotPreserved=True,
              disabled=True,schemaDriftRejected=True,productionAcceptance='unassessed')))


if __name__=='__main__':
    service = None
    if len(sys.argv) == 5:
        from functools import partial
        import service_trial
        service = partial(service_trial.run, java=sys.argv[3], jar=sys.argv[4])
    elif len(sys.argv) != 3:
        sys.exit('usage: test_cloud.py PG_BIN DENO [JAVA BOOT_JAR]')
    with tempfile.TemporaryDirectory() as folder:
        test(sys.argv[1],sys.argv[2],folder,service)
        import test_cloud_rows, test_cloud_rows_restore
        print('CLOUD_ROWS_RESTORE', json.dumps(test_cloud_rows_restore.exercise()), flush=True)
        print('CLOUD_ROWS', json.dumps(test_cloud_rows.exercise(sys.argv[1], sys.argv[2], folder, service)), flush=True)
