"""Steady-state capacity rehearsal, using an independently generated synthetic V4 history.

The 31-day prefill is not a cloud upload. Use a local V48 source and generate an
authenticated, exact historical starting image on the disposable B. Only subsequent
captures use the deployed protocol. Never accept a connection string or external key.
"""
from itertools import groupby
import hmac
import json
import secrets
import sys
import tempfile
import time
import zlib

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

import cipher_sync as sync
import cloud_lab
import cloud_restore
import test_segment_day
from test_cloud_segments import Capture, check, post, prepare


def seed_history(action, days):
    a,b=action.a,action.b
    check(a.info.host==b.info.host=='127.0.0.1' and a.info.dbname=='cloud_a'
          and b.info.dbname=='offline_trial','local only')
    for db in [a,b]:
        check(db.execute("SELECT current_setting('cluster_name') ~ '^sr_lab_[0-9a-f]{24}$'").fetchone()==(True,),'lab')
    keys=action.keys
    key=AESGCM(bytes.fromhex(keys['encryption']))
    meta,_=action.receipt()
    meta.pop('at')
    parts=dict(b.execute("SELECT name,payload FROM sr_cloud.parts WHERE name<>'_head'",binary=True))

    def seal(name,data):
        iv=secrets.token_bytes(12)
        return iv+key.encrypt(iv,zlib.compress(data,1),b'oneul/cloud/v1/'+name.encode())

    def set_part(name,blob,n):
        parts[name]=blob
        meta['parts'][name]=sync.digest(blob)
        meta['sizes'][name]=n

    # Use the same 100 people and 50 pairs, including the interaction trigger.
    for d in range(days):
        for minute in range(0,180,5):
            post(a,d*14400+minute*80,400,d*1440+minute,width=80)
        if d%5==0:
            print('V4_HISTORY_DAY',d+1,flush=True)
    a.execute('ANALYZE')
    with sync.transaction(a,read=True):
        meta['data']=sync.fingerprint(a)
        meta['seq']={s:[str(n),c] for s,(n,c) in sync.sequences(a).items()}
        meta['root']=a.execute("""SELECT encode(sha256(convert_to(
                    jsonb_build_array(%s::text,%s::jsonb,%s::jsonb)::text,'UTF8')),'hex')""",
                    (meta['shape'],json.dumps(meta['data']),json.dumps(meta['seq']))).fetchone()[0]
        for table in ['friend_chat_messages','write_requests']:
            # Test-only generation of a month-end image with real PG COPY escaping.
            set_part(table,seal(table,b''),0)
            directory=meta['segments'][table]={}
            order="floor(extract(epoch FROM r.created_at)/60)::int"
            hashes=dict(a.execute(f"""SELECT m,encode(sha256(string_agg(h,''::bytea ORDER BY h)),'hex')
                  FROM (SELECT {order} m,sha256(record_send(r)) h FROM shareroom_pilot.{table} r) x GROUP BY m"""))
            by_day=dict(a.execute(f"""SELECT d,encode(sha256(string_agg(h,''::bytea ORDER BY h)),'hex')
                  FROM (SELECT floor(extract(epoch FROM r.created_at)/86400)::int d,sha256(record_send(r)) h
                  FROM shareroom_pilot.{table} r) x GROUP BY d"""))
            with a.cursor().copy(f'COPY (SELECT {order},r.* FROM shareroom_pilot.{table} r ORDER BY r.created_at) TO STDOUT') as stream:
                records=((int(m),body) for row in stream for m,body in [bytes(row).split(b'\t',1)])
                for i,(day,items) in enumerate(groupby(records,lambda item:item[0]//1440)):
                    name=f'v4_{table}_{i}'
                    chunks=[]
                    entries=[]
                    plain=0
                    for m,rows in groupby(items,lambda item:item[0]):
                        data=b''.join(v for _,v in rows)
                        minute=m%1440
                        blob=seal(f'{name}:minute:{day}:{minute}:{hashes[m]}',data)
                        entries.append([minute,hashes[m],len(data),len(blob)])
                        chunks.append(blob)
                        plain+=len(data)
                    index=seal(f'{name}:dir:{day}',json.dumps(entries).encode())
                    directory[str(day)]=[i,by_day[day],len(index)]
                    set_part(name,index+b''.join(chunks),plain)
        with a.cursor().copy("COPY shareroom_pilot.interaction_inbox TO STDOUT") as stream:
            data=b''.join(stream)
        set_part('interaction_inbox',seal('interaction_inbox',data),len(data))
    parts['_head']=seal('_head',json.dumps(meta).encode())
    agg=sync.digest(','.join(f'{n}:{sync.digest(parts[n])}' for n in sorted(parts)).encode())
    ms=int(time.time()*1000)-500
    bound=hmac.new(keys['pin'].encode(),bytes.fromhex(keys['encryption']),'sha256').hexdigest()
    pin=hmac.new(bound.encode(),f"oneul-cloud-state|{meta['root']}|{agg}|{ms}".encode(),'sha256').hexdigest()
    with b.transaction():
        b.cursor().executemany("""INSERT INTO sr_cloud.parts(name,payload) VALUES (%s,%s)
                      ON CONFLICT(name) DO UPDATE SET payload=excluded.payload""",parts.items())
        b.execute("UPDATE sr_cloud.state SET snapshot=to_timestamp(%s/1000.0),root=%s,pin=%s",
                  (ms,meta['root'],pin))
    return dict(cipherBytes=sum(map(len,parts.values())),clearBytes=sum(meta['sizes'].values()),days=days,
                sourceBytes=a.execute("SELECT pg_database_size(current_database())").fetchone()[0],
                targetBytes=b.execute("SELECT pg_database_size(current_database())").fetchone()[0])


def exercise(binaries,deno,parent,days=31,service=None):
    with cloud_lab.lab(binaries,parent) as (a,b,cfg):
        prepare(a)
        action=Capture(a,b,cfg,deno)
        action.save()
        initial=seed_history(action,days)
        print('V4_FIXTURE',json.dumps(initial),flush=True)
        check(action.receipt()[1]['write_requests'].count(b'\n')==14400*days,'history')
        idle=action.save()
        check(idle['changed']==0,'month inventory')
        samples,alternatives={},{}
        minute=(days-1)*1440+180
        start=days*14400
        for count,width in [(80,80),(160,80),(200,200),(240,80),(320,80),(400,400),(400,200)]:
            post(a,start,count,minute,width=width)
            start+=count
            minute+=6
            sample=action.save()
            alternatives[f'{count}x{width}']=sample
            if count not in samples or sample['chargedBytes']>samples[count]['chargedBytes']:
                samples[count]=sample
            print('V4_METER',count,width,json.dumps(sample),flush=True)
        started=time.monotonic()
        receipt=cloud_restore.read_cloud(b,action.keys)
        fetch=round(time.monotonic()-started,3)
        check(receipt[1]['write_requests'].count(b'\n')==start,'month end')
        restored=cloud_lab.replay(receipt,binaries,parent,service=service)
        restored['fetchSeconds']=fetch
        restored['totalSeconds']=round(time.monotonic()-started,3)
        with sync.transaction(a,read=True):
            check(receipt[0]['data']==sync.fingerprint(a) and receipt[0]['seq']==sync.sequences(a),'live source')
        charge=test_segment_day.measured(samples)
        windows={}
        for pattern in ('smooth','burst','split'):
            for position in (0,630,1260):
                sample=test_segment_day.simulate(position,charge,profile=pattern)
                check(not sample['held'] and sample['used']<=test_segment_day.CAP
                      and sample['applied']==28800 and sample['maxSlotSeconds']<=180,'daily budget')
                windows[pattern+'-'+str(position)]=sample
        return dict(seed=initial,rows=start,idle=idle,samples=samples,variants=alternatives,
                    windows=windows,replay=restored)


if __name__=='__main__':
    service=None
    if len(sys.argv)==5:
        import service_trial
        from functools import partial
        service=partial(service_trial.run,java=sys.argv[3],jar=sys.argv[4])
    elif len(sys.argv)!=3:
        sys.exit('usage: test_segment_month.py PG_BIN DENO [JAVA BOOT_JAR]')
    with tempfile.TemporaryDirectory() as folder:
        print('V4_MONTH',json.dumps(exercise(sys.argv[1],sys.argv[2],folder,service=service)),flush=True)
