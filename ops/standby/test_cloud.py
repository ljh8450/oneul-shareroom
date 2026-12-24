"""Loopback only, V48 migration fixture. No cloud profiles, DB secrets or network in tests."""
from pathlib import Path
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
import archive


def check(ok, problem):
    if not ok:
        raise AssertionError(problem)


def test(binaries, deno, parent):
    with cloud_lab.lab(binaries, parent) as (a, b, cfg):
        print('CLOUD_LAB_READY',flush=True)
        import test_cloud_cron
        print('CLOUD_CRON_CHECK',json.dumps(test_cloud_cron.test(b)),flush=True)
        keys=dict(encryption=secrets.token_hex(32),pin=secrets.token_hex(32))
        with cipher_sync.transaction(a,read=True):
            keys.update(shape=cipher_sync.catalog(a),history=cipher_sync.fingerprint(a)['flyway_schema_history'])
        secret=secrets.token_hex(32)
        start=int(time.time())-12
        cfg.update(keys=keys,secret=secret,tables=cipher_sync.TABLES,sequences=cipher_sync.SEQUENCES)
        def call(n):
            stamp=start+n
            request=dict(cfg,stamp=stamp,mac=hmac.new(secret.encode(),f'oneul-cloud-v1|{stamp}'.encode(),'sha256').hexdigest())
            env={k:v for k,v in os.environ.items() if k.upper() in ('PATH','SYSTEMROOT','WINDIR','DENO_DIR','TMP','TEMP','HOME','USERPROFILE','LOCALAPPDATA','APPDATA')}
            env['DENO_NO_UPDATE_CHECK']='1'
            ports=','.join('127.0.0.1:'+str(cfg[side]['port']) for side in ('source','target'))
            result=subprocess.run([str(deno),'run','--no-config','--node-modules-dir=none','--cached-only','--no-prompt',
                '--allow-env',  # explicit clean env above; no caller PG or cloud configuration
                '--allow-net='+ports,str(Path(__file__).with_name('cloud_test.mjs'))],
                env=env,input=json.dumps(request).encode(),capture_output=True,timeout=55)
            if result.returncode:
                import re
                details=re.findall(rb'(?:Requires (?:env|read|net) access to [a-zA-Z_"]+|NotCapable|SyntaxError|Module not found|[A-Za-z]+Error|cloud_test.mjs:[0-9]+)',result.stderr)
                raise RuntimeError(('deno',details[:4]))
            parsed=json.loads(result.stdout)
            if 'code' in parsed or parsed.get('error')=='driver':
                raise AssertionError((n,parsed))
            return parsed

        def state():
            return b.execute('SELECT runs,snapshot,pin FROM sr_cloud.state').fetchone()
        check(call(1)==dict(runs=1,changed=117),'initial')
        check(call(1).get('error')=='replay','duplicate')
        check(call(2)==dict(runs=2,changed=0),'pulse')
        with a.transaction():
            a.execute("UPDATE shareroom_pilot.personal_tasks SET title='새로운 업무'||chr(9)||chr(10)")
            a.execute("SELECT setval('shareroom_pilot.team_notice_generation',9007199254740993,true)")
        check(call(3)==dict(runs=3,changed=1),'update')
        mt,rows=cloud_restore.read_cloud(b,keys)
        check(mt['seq']['team_notice_generation']==[9007199254740993,True],'int64')
        check('새로운 업무'.encode() in rows['personal_tasks'],'utf8')
        print('CLOUD_REPLAY',json.dumps(cloud_lab.replay((mt,rows),binaries,parent)),flush=True)
        a.execute('DELETE FROM shareroom_pilot.personal_tasks')
        check(call(4)==dict(runs=4,changed=1),'delete')
        meta,rows=cloud_restore.read_cloud(b,keys,round(mt['at']*1000))
        check(rows['personal_tasks']==b'','empty')
        with cipher_sync.transaction(a,read=True):
            check(meta['data']==cipher_sync.fingerprint(a) and meta['shape']==cipher_sync.catalog(a)
                  and meta['seq']==cipher_sync.sequences(a),'source')
            for name in cipher_sync.TABLES:
                with a.cursor().copy('COPY shareroom_pilot.'+name+' TO STDOUT') as stream:
                    check(b''.join(stream)==rows[name],'binary round trip')
        stable=state()
        keep=keys['encryption']
        keys['encryption']=secrets.token_hex(32)
        check(call(5).get('error')=='integrity' and stable==state(),'key mismatch on unchanged tick')
        keys['encryption']=keep
        a.execute('ALTER TABLE shareroom_pilot.accounts ADD COLUMN drift int')
        check(call(6).get('error')=='schema' and stable==state(),'drift')
        a.execute('ALTER TABLE shareroom_pilot.accounts DROP COLUMN drift')
        b.execute("UPDATE sr_cloud.parts SET payload='x' WHERE name='accounts'")
        check(call(7).get('error')=='integrity' and stable==state(),'tamper')
        try:
            cloud_restore.read_cloud(b,keys)
        except archive.Refused:
            pass
        else:
            raise AssertionError('restore')
        b.execute('UPDATE sr_cloud.state SET budget=used')
        check(call(8).get('error')=='budget' and stable==state(),'budget')
        b.execute('UPDATE sr_cloud.state SET active=false')
        check(call(9).get('error')=='paused' and stable==state(),'stopped')
        print('CLOUD_SYNC_CHECK',json.dumps(dict(initial=117,unchanged=0,modified=1,deleted=1,seq=13,
              authenticated=True,staleRejected=True,duplicateRejected=True,tamperRejected=True,budgetRejected=True,
              unchangedWrongKeyRejected=True,copyRoundTrip=True,
              disabled=True,schemaDriftRejected=True,productionAcceptance='unassessed')))


if __name__=='__main__':
    with tempfile.TemporaryDirectory() as folder:
        test(sys.argv[1],sys.argv[2],folder)
