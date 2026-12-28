"""Authenticated V4 upgrade, 4096-row crossing and real offline replay, PG17 loopback only."""
import hmac
import json
import os
from pathlib import Path
import secrets
import subprocess
import sys
import tempfile
import time

import cipher_sync
import cloud_lab
import cloud_restore
import pg_meter
from test_cloud_rows import LAB_ENV


def check(ok, name):
    if not ok:
        raise AssertionError('V4: ' + name)


def prepare(a):
    a.execute("""
       INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
       SELECT md5('v4-user'||n)::uuid,'https://accounts.invalid','v4-user'||n,'사용자'||n,'2025-12-31'
       FROM generate_series(0,99) n;
       INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
       SELECT md5('v4-room'||n)::uuid,md5('v4-user'||(2*n))::uuid,md5('v4-user'||(2*n+1))::uuid,
              '2025-12-31','2025-12-31' FROM generate_series(0,49) n
    """,prepare=False)


def post(a, start, count, minute, *, width=80):
    # Each block of 100 covers both senders of every room. Body is 40 bytes.
    a.execute("""
        WITH items AS (
            INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
            SELECT gen_random_uuid(), md5('v4-room'||((n%%100)/2))::uuid,
                   md5('v4-user'||(n%%100))::uuid,repeat('글',10)||lpad(n::text,10,'0'),
                   '2026-01-01 00:00:00+00'::timestamptz + make_interval(mins=>%s+(n-%s)/%s)
            FROM generate_series(%s::int,%s::int) n RETURNING id,author_id,created_at
        )
        INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids,created_at)
        SELECT author_id,'postFriendChat',gen_random_uuid(),sha256(uuid_send(id)),jsonb_build_array(id),created_at
        FROM items
    """, (minute, start, width, start, start+count-1))


class Capture:
    def __init__(self,a,b,cfg,deno):
        self.a,self.b,self.deno=a,b,deno
        self.keys=dict(encryption=secrets.token_hex(32), pin=secrets.token_hex(32), schema=cfg['schema'])
        with cipher_sync.transaction(a, read=True):
            self.keys.update(shape=cipher_sync.catalog(a, cfg['schema']),
                             history=cipher_sync.fingerprint(a, cfg['schema'])['flyway_schema_history'])
        self.secret=secrets.token_hex(32)
        self.cfg=dict(cfg,secret=self.secret,tables=cipher_sync.table_names(cfg['schema']),sequences=cipher_sync.SEQUENCES)
        self.env={k:v for k,v in os.environ.items() if k.upper() in LAB_ENV}
        self.env['DENO_NO_UPDATE_CHECK']='1'
        self.stamp=0

    def save(self, *, segments=True, error=None):
        def mark():
            return self.b.execute("SELECT runs,root,pin,snapshot FROM sr_cloud.state").fetchone()
        prior=mark()
        self.stamp=max(int(time.time())-2,self.stamp+1)
        if self.stamp>int(time.time())+38:
            time.sleep(self.stamp-int(time.time())-36)
        mac=hmac.digest(self.secret.encode(), f'oneul-cloud-v1|{self.stamp}'.encode(), 'sha256').hex()
        obj=dict(self.cfg,keys=dict(self.keys,segments=segments),stamp=self.stamp,mac=mac)
        start=time.monotonic()
        with pg_meter.measure(self.a,self.b,obj,True) as (request,meter):
            ports=','.join('127.0.0.1:'+str(request[side]['port']) for side in ('source','target'))
            proc=subprocess.run([str(self.deno),'run','--no-config','--node-modules-dir=none','--cached-only',
                                 '--no-prompt','--allow-env','--allow-net='+ports,
                                 str(Path(__file__).with_name('cloud_test.mjs'))],
                                env=self.env,input=json.dumps(request).encode(),capture_output=True,timeout=58)
        check(proc.returncode==0,'worker')
        result=json.loads(proc.stdout)
        if error:
            check(result.get('error') in error and mark()==prior, 'watermark '+str(result))
        else:
            check(result.get('runs')==prior[0]+1,'commit '+str(result))
            check(0<meter['totalBytes']<=meter['chargedBytes'],'meter '+str(meter))
        return dict(**meter, seconds=round(time.monotonic()-start,3), **result)

    def receipt(self):
        meta,rows=cloud_restore.read_cloud(self.b,self.keys)
        with cipher_sync.transaction(self.a,read=True):
            check(meta['data']==cipher_sync.fingerprint(self.a,meta.get('schema',48))
                  and meta['seq']==cipher_sync.sequences(self.a),'source')
        return meta,rows


def exercise(binaries,deno,parent,service=None):
    with cloud_lab.lab(binaries,parent) as (a,b,cfg):
        prepare(a)
        action=Capture(a,b,cfg,deno)
        result={'legacy':action.save(segments=False)}
        check(action.receipt()[0]['v']==2,'initial format')
        post(a,0,400,0,width=400)
        result['rows']=action.save(segments=False)
        check(action.receipt()[0]['v']==3,'row promotion')
        post(a,400,3697,1)
        result['old4097']=action.save(segments=False,error={'transfer'})
        check(cloud_restore.read_cloud(b,action.keys)[1]['write_requests'].count(b'\n')==400,'old preserved')
        for table in ('friend_chat_messages','write_requests'):
            a.execute(f"DELETE FROM {table} WHERE created_at>'2026-01-01 00:00:00+00'")
        post(a,400,1,1,width=400)
        result['upgrade']=action.save()
        check(action.receipt()[0]['v']==4,'promotion')
        count=401
        for i in range(1,10):
            n=399 if i==1 else 400
            post(a,count,n,i,width=400)
            result['burst']=action.save()
            count+=n
        for n in [95,1,1]:
            post(a,count,n,10,width=400)
            count+=n
            result[str(count)]=action.save()
            check(action.receipt()[1]['write_requests'].count(b'\n')==count,'count')
        result['idle']=action.save()
        post(a,count,240,11)
        count+=240
        result['steady']=action.save()
        post(a,count,160,14)
        count+=160
        result['next']=action.save()
        post(a,count,400,1440,width=400)
        result['day2']=action.save()
        old=action.receipt()
        check(old[1]['friend_chat_messages'].count(b'\n')==count+400,'day2')
        a.execute("""UPDATE friend_chat_messages SET body='수정'||chr(9)||chr(10)||chr(92)
                     WHERE sequence=(SELECT min(sequence) FROM friend_chat_messages)""")
        result['historicalEdit']=action.save()
        a.execute("DELETE FROM friend_chat_messages WHERE created_at>='2026-01-02'")
        result['retired']=action.save()
        post(a,count+400,80,2880)
        result['reused']=action.save()
        check(action.save(segments=False,error={'integrity'})['error']=='integrity','legacy rejection')
        receipt=action.receipt()
        check(receipt[1]['friend_chat_messages'].count(b'\n')==count+80 and
              '수정'.encode() in receipt[1]['friend_chat_messages'],'updates')
        result['replay']=cloud_lab.replay(receipt,binaries,parent,service=service)
        a.execute("UPDATE friend_chat_messages SET body=repeat('x',1200) WHERE created_at<'2026-01-01 00:01:00+00'")
        result['oversize']=action.save(error={'transfer'})
        check(cloud_restore.read_cloud(b,action.keys)[1]==receipt[1],'previous preserved')
        # Removing one pair can touch every minute. Never sign an incomplete erasure.
        a.execute("UPDATE friend_chat_messages SET body='reset' WHERE created_at<'2026-01-01 00:01:00+00'")
        action.save()
        latest=action.receipt()
        a.execute("DELETE FROM friendships WHERE id=md5('v4-room0')::uuid")
        result['cascade']=action.save(error={'transfer'})
        check(cloud_restore.read_cloud(b,action.keys)[1]==latest[1],'previous after cascade')
        b.execute("UPDATE sr_cloud.parts SET payload=set_byte(payload,0,255-get_byte(payload,0)) WHERE name='v4_write_requests_0'")
        result['tamper']=action.save(error={'integrity'})
        import archive
        try:
            cloud_restore.read_cloud(b,action.keys)
        except archive.Refused:
            result['tamperRestoreRejected']=True
        else:
            raise AssertionError('tampered restore')
        return result


if __name__=='__main__':
    service=None
    if len(sys.argv)==5:
        import service_trial
        from functools import partial
        service=partial(service_trial.run,java=sys.argv[3],jar=sys.argv[4])
    elif len(sys.argv)!=3:
        sys.exit('usage: test_cloud_segments.py PG_BIN DENO [JAVA BOOT_JAR]')
    with tempfile.TemporaryDirectory() as root:
        print('V4_CHECK',json.dumps(exercise(sys.argv[1],sys.argv[2],root,service)),flush=True)
