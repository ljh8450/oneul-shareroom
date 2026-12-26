"""One transaction per phase. Only for trusted, independently reviewed V48 or V49 archives."""
from collections import Counter
import hashlib
import io
from pathlib import Path
import re
import secrets
import subprocess as sp
import threading

import archive
import connection_policy
from archive import require

ROOT = Path(__file__).parent
# No real COPY data, identifiers or sequence states in the rehearsal.
FIXTURE = b"""
SET LOCAL search_path = shareroom_pilot, pg_catalog;
DO $fixture$
DECLARE
 target text := CASE WHEN EXISTS (SELECT FROM pg_attribute WHERE attrelid='file_assets'::regclass
                 AND attname='preparation_id' AND NOT attisdropped) THEN '49' ELSE '48' END;
BEGIN
 IF EXISTS (SELECT FROM pg_attribute WHERE attrelid='flyway_schema_history'::regclass
            AND attname='installed_rank' AND NOT attisdropped) THEN
   INSERT INTO flyway_schema_history
    (installed_rank,version,description,type,script,checksum,installed_by,installed_on,execution_time,success)
    VALUES (1,target,'Synthetic','SQL','fixture.sql',0,'fixture',CURRENT_TIMESTAMP,1,true);
 ELSE
   INSERT INTO flyway_schema_history(version,success) VALUES (target,true);
 END IF;
END
$fixture$;
INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
 VALUES ('00000000-0000-4000-8000-000000000001','https://issuer.invalid','standby-1','Synthetic');
INSERT INTO personal_tasks(id,owner_id,title)
 VALUES ('00000000-0000-4000-8000-000000000002','00000000-0000-4000-8000-000000000001','standby-v1');
SET LOCAL search_path = pg_catalog;
"""
SAMPLE = b"""
SELECT count(*)=1 FROM shareroom_pilot.accounts a JOIN shareroom_pilot.personal_tasks t
 ON a.id=t.owner_id WHERE t.title='standby-v1' AND a.display_name='Synthetic';
"""
MAX_BYTES = 96 * 1024 * 1024


def profile_env(profile, service, source, target):
    profile = archive.external(profile)
    archive.private(profile.parent)
    archive.private(profile)
    require(connection_policy.PROJECT.fullmatch(source) and connection_policy.PROJECT.fullmatch(target)
            and source != target, 'target')
    connection_policy.validate(profile, service, subscriber_source='db.' + source + '.supabase.co')
    fields = connection_policy._read_profile(profile, service)
    require((fields['host'] == 'db.' + target + '.supabase.co' and fields['user'] == 'postgres')
            or (connection_policy.POOLER.fullmatch(fields['host'])
                and fields['user'] == 'postgres.' + target), 'destination')
    require(fields.get('require_auth') == 'scram-sha-256', 'authentication')
    return dict(archive.clean_env(), PGSERVICE=service, PGSERVICEFILE=str(profile),
                PGCONNECT_TIMEOUT='10', PGSSLMODE='verify-full', PGGSSENCMODE='disable',
                PGCLIENTENCODING='UTF8', PGAPPNAME='oneul-offline-review')


def section(bundle, identity, name):
    args = ['pg_restore','-w','--no-owner','--no-privileges','--no-tablespaces',
            '--exit-on-error','--schema=shareroom_pilot','--section=' + name,'-f','-']
    with (bundle / archive.CIPHER).open('rb') as source:
        with archive.child(['age','-d','-i',str(identity)], stdin=source) as plain:
            with archive.child(args, stdin=plain) as output:
                content = output.read(MAX_BYTES + 1)
                require(0 < len(content) <= MAX_BYTES, 'section')
            while plain.read(archive.CHUNK):
                pass
    if name != 'data':
        # Trusted DDL is still required. Do not allow separate psql commands or data sections.
        for line in content.splitlines():
            if line.lstrip().startswith(b'\\'):
                require(re.fullmatch(rb'\\(?:un)?restrict [A-Za-z0-9]+', line), 'meta')
            require(not re.match(rb'(?i)^(COPY|RESET ROLE|COMMIT|ROLLBACK)\b', line), 'ddl')
    return content


def row_key(data, salt):
    return hashlib.sha256(salt + data).digest()


def data_blocks(content, salt):
    """Build a closed inventory of COPY blocks and numeric sequence values only."""
    expected = archive.expected_records(False)
    tables, sequences, sql = {}, {}, io.BytesIO()
    lines = iter(io.BytesIO(content))
    for raw in lines:
        line = raw.rstrip(b'\r\n')
        if line.startswith(b'COPY '):
            match = re.fullmatch(rb'COPY shareroom_pilot\.([a-z_0-9]+) (\([a-z_0-9", ]+\)) FROM stdin;', line)
            require(match and match[1] in expected[b'TABLE DATA'] and match[1] not in tables, 'table')
            cols = match[2][1:-1].split(b', ')
            require(all(re.fullmatch(rb'"?[a-z_][a-z_0-9]*"?', col) for col in cols), 'column')
            rows = Counter()
            sql.write(line + b'\n')
            for row in lines:
                value = row.rstrip(b'\r\n')
                sql.write(value + b'\n')
                if value == b'\\.':
                    break
                require(len(value.split(b'\t')) == len(cols), 'row')
                rows[row_key(value, salt)] += 1
            else:
                raise archive.Refused('truncated-copy')
            tables[match[1]] = (match[2], rows)
        elif line.startswith(b'SELECT pg_catalog.setval('):
            match = re.fullmatch(rb"SELECT pg_catalog.setval\('shareroom_pilot\.([a-z_0-9]+)', (-?\d+), (true|false)\);", line)
            require(match and match[1] in expected[b'SEQUENCE SET'] and match[1] not in sequences, 'sequence')
            sequences[match[1]] = match[2] + b'|' + match[3][:1]
            sql.write(line + b'\n')
        else:
            require(not line or line.startswith((b'--', b'SET ', b'SELECT pg_catalog.set_config(',
                                                 b'\\restrict ', b'\\unrestrict ')), 'unexpected-data')
    require(set(tables) == expected[b'TABLE DATA'] and set(sequences) == expected[b'SEQUENCE SET'], 'inventory')
    return sql.getvalue(), tables, sequences


def send(session, sql):
    session.stdin.write(sql + b'\n')
    session.stdin.flush()


def result(session, step):
    line = session.stdout.readline()
    require(line, step)
    return line.rstrip(b'\r\n')


def compare(session, tables, sequences, salt):
    marker = secrets.token_hex(20).encode('ascii')
    # Consume output table by table. Do not write the COPY text or row hashes to disk.
    for name, (columns, expected) in tables.items():
        send(session, b'COPY shareroom_pilot.' + name + b' ' + columns + b' TO STDOUT;\n\\echo ' + marker)
        seen = Counter()
        while (raw := result(session, 'copy-read')) != marker:
            seen[row_key(raw, salt)] += 1
        require(seen == expected, 'table-content')
    for name, expected in sequences.items():
        send(session, b'SELECT last_value,is_called FROM shareroom_pilot.' + name + b';')
        require(result(session, 'sequence-read') == expected, 'sequence-content')
    layout = archive.expected_records(False)
    for name in layout[b'TABLE'] - layout[b'TABLE DATA']:
        send(session, b'SELECT NOT EXISTS (SELECT FROM shareroom_pilot.' + name + b');')
        require(result(session, 'volatile-read') == b't', 'volatile')


def transfer(bundle, identity, env, database, *, apply=False):
    require(database in ('postgres', 'offline_trial'), 'database')
    archive.verify(bundle, identity)
    pre, post = (section(bundle, identity, section_name) for section_name in ('pre-data','post-data'))
    salt = secrets.token_bytes(32)
    if apply:
        body, tables, sequences = data_blocks(section(bundle, identity, 'data'), salt)
    else:
        body = FIXTURE
    args = [archive.executable('psql'), '-X', '-w', '-qAt', '-v', 'ON_ERROR_STOP=1',
            '-v', 'sr_target_db=' + database, '-d', database, '-f', '-']
    if apply:
        args[1:1] = ['-v', 'sr_apply=1']
    marker = b'STAGE_COMMITTED' if apply else b'STAGE_ROLLED_BACK'
    with sp.Popen(args, stdin=sp.PIPE, stdout=sp.PIPE, stderr=sp.DEVNULL, env=env) as session:
        watchdog = threading.Timer(480, session.kill)
        watchdog.daemon = True
        watchdog.start()
        try:
            send(session, (ROOT / 'offline-start.sql').read_bytes())
            require(result(session,'preflight') == b'STAGE_READY', 'start')
            send(session, pre)
            send(session, b"SET LOCAL search_path=pg_catalog; SET LOCAL statement_timeout='90s';")
            send(session, body)
            send(session, post)
            send(session, b"SET LOCAL search_path=pg_catalog; SET LOCAL statement_timeout='90s';\n\\echo CHECK_DATA")
            while result(session,'restore') != b'CHECK_DATA':
                pass
            if apply:
                compare(session, tables, sequences, salt)
            else:
                send(session, SAMPLE)
                require(result(session,'sample') == b't', 'fixture')
            send(session, (ROOT / 'offline-finish.sql').read_bytes())
            session.stdin.close()
            last = None
            for line in session.stdout:
                if line.strip():
                    last = line.strip()
            require(session.wait(timeout=10) == 0 and last == marker, 'unconfirmed')
        finally:
            watchdog.cancel()
            if session.poll() is None:
                session.kill()
    return 'committed' if apply else 'rolled-back'


def confirmed(env, sql):
    run = sp.run([archive.executable('psql'), '-X', '-w', '-qAt', '-v', 'ON_ERROR_STOP=1',
                  '-d', 'postgres', '-f', '-'], env=env, input=b'BEGIN READ ONLY;\n' + sql + b'\nCOMMIT;\n',
                 stdout=sp.PIPE, stderr=sp.DEVNULL, timeout=35)
    return run.returncode == 0 and run.stdout.strip() == b't'


EMPTY = b"""
SELECT current_user='postgres' AND current_database()='postgres'
   AND to_regnamespace('shareroom_pilot') IS NULL AND to_regrole('sr_snapshot_owner') IS NULL
   AND to_regnamespace('sr_guard') IS NULL
   AND NOT EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                   WHERE datname=current_database()))
   AND NOT EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database());
"""
SEALED = b"""
SELECT NOT (r.rolcanlogin OR r.rolsuper OR r.rolbypassrls OR r.rolcreatedb OR r.rolcreaterole
            OR r.rolinherit OR r.rolreplication)
   AND r.rolconnlimit=0 AND NOT pg_has_role(current_user,r.oid,'SET')
   AND NOT pg_has_role(current_user,r.oid,'USAGE')
   AND NOT EXISTS (SELECT FROM aclexplode(coalesce(n.nspacl,acldefault('n',r.oid))) a
                   WHERE a.grantee<>r.oid)
   AND (SELECT count(*) FROM pg_class WHERE relnamespace=n.oid AND relkind='r' AND relowner=r.oid)=120
   AND (SELECT count(*) FROM pg_class WHERE relnamespace=n.oid AND relkind='S' AND relowner=r.oid)=14
   AND NOT EXISTS (SELECT FROM pg_stat_activity WHERE usesysid=r.oid)
   AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname='shareroom_runtime')
FROM pg_roles r JOIN pg_namespace n ON n.nspowner=r.oid
WHERE r.rolname='sr_snapshot_owner' AND n.nspname='shareroom_pilot';
"""


def sync_once(bundle, identity, profile, service, source, target, password, notify, *, apply=False):
    """Use only a reviewed B profile. Password is passed solely to the temporary psql clients."""
    env = profile_env(profile, service, source, target)
    require(password and not any(c in password for c in '\r\n\x00'), 'password')
    env['PGPASSWORD'] = password
    try:
        notify('preflight')
        require(confirmed(env, EMPTY), 'empty')
        notify('synthetic')
        require(transfer(bundle, identity, env, 'postgres') == 'rolled-back', 'rehearse')
        require(confirmed(env, EMPTY), 'rollback')
        notify('empty-after-rollback')
        if apply:
            notify('staging')
            require(transfer(bundle, identity, env, 'postgres', apply=True) == 'committed', 'commit')
            notify('committed')
            require(confirmed(env, SEALED), 'postcheck')
            notify('sealed')
    finally:
        env.pop('PGPASSWORD', None)
