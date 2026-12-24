"""Optional, disposable application check. Only call *after* validating a restore.

The caller supplies trusted JDK 25 and bootJar paths. No production credentials,
JVM options or configuration files are inherited. The service sees only rows
created after the lab's fence and never has access to the source or standby.
"""
from pathlib import Path
import os
import re
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
import zipfile

from psycopg import sql


def _require(ok, label):
    if not ok:
        raise RuntimeError('service-' + label)


def _local(db, parent):
    info = db.info
    _require(info.host == info.hostaddr == '127.0.0.1' and info.dbname == 'sr_replay'
             and info.user == 'postgres' and info.server_version // 10000 == 17
             and db.autocommit and not info.transaction_status, 'connection')
    nonce, data, good = db.execute("""
        SELECT current_setting('cluster_name'), current_setting('data_directory'),
               current_database()='sr_replay' AND current_user=session_user AND session_user='postgres'
               AND inet_server_addr()=inet '127.0.0.1' AND inet_server_port()=%s
               AND current_setting('listen_addresses')='127.0.0.1'
               AND NOT EXISTS (SELECT FROM pg_stat_activity
                   WHERE datname=current_database() AND pid<>pg_backend_pid())
    """, (info.port,)).fetchone()
    path = Path(data).resolve(strict=True)
    _require(good and re.fullmatch('sr_lab_[0-9a-f]{24}', nonce)
             and path.name == 'data' and path.parent.name.startswith(nonce + '_')
             and path.parent.parent.samefile(parent), 'lab')
    return nonce


# Restrict SELECT and mutation to new trial rows, even for the tables used to
# persist Spring sessions. Only sync_lab's fresh PG17 data directory is allowed.
_TABLES = ('accounts', 'account_deletion_ledger', 'operator_roles', 'ai_usage_readers',
           'incident_operators', 'spring_session', 'spring_session_attributes',
           'write_requests', 'personal_tasks', 'preparations', 'meetings', 'memberships',
           'teams', 'team_entitlements', 'api_traffic_totals', 'service_active_days')


def _role(db):
    password = secrets.token_hex(32)
    verifier = db.pgconn.encrypt_password(password.encode(), b'sr_service_trial', b'scram-sha-256')
    with db.transaction():
        db.execute('SET LOCAL search_path = shareroom_pilot')
        db.execute('SET LOCAL row_security = on')
        _require(db.execute("""
            SELECT NOT EXISTS (SELECT FROM pg_policies WHERE schemaname='shareroom_pilot')
        """).fetchone() == (True,), 'fence')
        db.execute(sql.SQL("CREATE ROLE sr_service_trial LOGIN CONNECTION LIMIT 5 PASSWORD {}")
                   .format(sql.Literal(verifier.decode('ascii'))))
        db.execute("""
            REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot FROM PUBLIC;
            GRANT USAGE ON SCHEMA shareroom_pilot TO sr_service_trial;
            GRANT EXECUTE ON FUNCTION account_identity_hash(text,text) TO sr_service_trial;
            ALTER VIEW effective_team_entitlements SET (security_invoker=true);
            ALTER VIEW visible_team_meetings SET (security_invoker=true);
            GRANT SELECT ON effective_team_entitlements,visible_team_meetings TO sr_service_trial;
            GRANT INSERT ON accounts, personal_tasks, write_requests, service_active_days TO sr_service_trial;
            GRANT UPDATE(display_name) ON accounts TO sr_service_trial;
            GRANT INSERT, UPDATE ON api_traffic_totals TO sr_service_trial;
            GRANT INSERT, UPDATE, DELETE ON spring_session, spring_session_attributes TO sr_service_trial;
        """, prepare=False)
        for name in _TABLES:
            # Separate statements leave every restored row marked NULL. Subsequent
            # inserts by Spring have the marker even during the INSERT policy check.
            db.execute(sql.SQL("""
                ALTER TABLE {t} ADD COLUMN sr_trial_row boolean;
                ALTER TABLE {t} ALTER COLUMN sr_trial_row SET DEFAULT true;
                ALTER TABLE {t} ENABLE ROW LEVEL SECURITY;
                CREATE POLICY trial ON {t} TO sr_service_trial
                    USING (sr_trial_row IS TRUE) WITH CHECK (sr_trial_row IS TRUE);
                GRANT SELECT ON {t} TO sr_service_trial
            """).format(t=sql.Identifier(name)), prepare=False)
        db.execute('SET LOCAL ROLE sr_service_trial')
        for name in _TABLES + ('visible_team_meetings', 'effective_team_entitlements'):
            _require(db.execute(sql.SQL('SELECT NOT EXISTS (TABLE {})').format(
                sql.Identifier(name))).fetchone() == (True,), 'visibility')
    return password


def _classpath(jar, home):
    # Extract only bootJar classes and immediate library jars into the lab.
    classes, libs = home / 'classes', home / 'libs'
    classes.mkdir()
    libs.mkdir()
    with zipfile.ZipFile(jar) as source:
        for entry in source.infolist():
            name = entry.filename
            if entry.is_dir():
                continue
            if name.startswith('BOOT-INF/classes/'):
                entry_path = classes / name.removeprefix('BOOT-INF/classes/')
            elif re.fullmatch(r'BOOT-INF/lib/[\w.+-]+\.jar', name):
                entry_path = libs / Path(name).name
            else:
                continue
            _require(entry_path.resolve().is_relative_to(home), 'jar')
            entry_path.parent.mkdir(parents=True, exist_ok=True)
            with source.open(entry) as stream, entry_path.open('xb') as dest:
                shutil.copyfileobj(stream, dest)
    _require((classes / 'com/oneul/shareroom/ShareroomApplication.class').is_file(), 'bootjar')
    return os.pathsep.join(('classes', 'libs/*'))


def _probe(command, options, start):
    # Record receipt of each flushed marker on a single monotonic clock. No
    # child logs, exceptions, HTTP bodies or credentials leave this process.
    stages = b'BOOT LOGIN WRITE READ MATCH RESTART VERIFY DONE'.split()
    observed = {}

    def collect(stream):
        for line in stream:
            if line.startswith(b'TRIAL ') and line[6:].strip() in stages:
                observed[line[6:].strip()] = round(time.monotonic() - start, 3)

    with subprocess.Popen(command, **options) as child:
        reader = threading.Thread(target=collect, args=(child.stdout,))
        reader.start()
        try:
            child.wait(timeout=180)
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
        finally:
            reader.join()
    _require(child.returncode == 0 and list(observed) == stages,
             next(reversed(observed)).decode() if observed else 'start')
    return observed[b'READ'], observed[b'MATCH']


def run(db, folder, *, java, jar):
    start = time.monotonic()
    parent = Path(folder).resolve(strict=True)
    nonce = _local(db, parent)
    jvm, boot = (Path(path).resolve(strict=True) for path in (java, jar))
    suffix = '.exe' if os.name == 'nt' else ''
    javac = jvm.with_name('javac' + suffix)
    _require(jvm.name == 'java' + suffix and javac.is_file() and boot.is_file(), 'tools')
    with tempfile.TemporaryDirectory(prefix='sr_app_', dir=parent) as directory:
        home = Path(directory)
        env = {key: os.environ[key] for key in ('SystemRoot', 'WINDIR') if key in os.environ}
        env.update(HOME=directory, TMPDIR=directory, TEMP=directory, TMP=directory)
        options = dict(cwd=home, env=env, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                       stderr=subprocess.DEVNULL, creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0))
        classpath = _classpath(boot, home)
        compile_trial = subprocess.run([javac, '-proc:none', '-encoding', 'UTF-8', '-cp', classpath,
                                       '-d', 'classes', Path(__file__).with_name('ServiceTrial.java')],
                                      timeout=60, **options)
        _require(compile_trial.returncode == 0, 'compile')
        _require(_local(db, parent) == nonce, 'target')
        env.update(TRIAL_CLUSTER=nonce, TRIAL_PORT=str(db.info.port),
                   SPRING_DATASOURCE_PASSWORD=_role(db))
        try:
            write, read = _probe([jvm, '-Xmx512m', '-Djava.io.tmpdir=.', '-Duser.home=.',
                                  '-cp', classpath, 'ServiceTrial'], options, start)
        finally:
            env.pop('SPRING_DATASOURCE_PASSWORD')
            db.execute('ALTER ROLE sr_service_trial NOLOGIN PASSWORD NULL')
        _require(db.execute("""
            SELECT NOT EXISTS (SELECT FROM pg_stat_activity WHERE usename='sr_service_trial')
               AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname='sr_service_trial' AND rolcanlogin)
        """).fetchone() == (True,), 'shutdown')
    return dict(oidc='synthetic-loopback', anonymous=401, authenticated=200, write=201, read=200,
                firstWriteSeconds=write, firstReadSeconds=read,
                csrfRejected=403, restart='Spring context', sessionRetained=True, retry=200, uniqueRows=1,
                isolated=True, serviceSeconds=round(time.monotonic() - start, 3))
