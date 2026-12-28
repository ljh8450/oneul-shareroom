"""Disposable PG17 source and sealed standby for the offline cloud sync tests."""
from contextlib import contextmanager
import os
from pathlib import Path
import re
import secrets
import subprocess
import tempfile
import time

import psycopg
from psycopg import sql

import archive
import cipher_sync
from sync_lab import cluster


HERE = Path(__file__).resolve().parent
MIGRATIONS = HERE.parents[1] / 'backend/src/main/resources/db/migration'


def _bootstrap_login(db, role):
    # Only the lab's internal setup sessions use sync_lab.connect's verifier.
    verifier = db.execute("SELECT rolpassword FROM pg_authid WHERE rolname='postgres'").fetchone()[0]
    db.execute(sql.SQL('CREATE ROLE {} LOGIN NOSUPERUSER PASSWORD {}').format(
        sql.Identifier(role), sql.Literal(verifier)))


def _client(db, role):
    # Never pass the bootstrap password to an application client or subprocess.
    password = secrets.token_hex(32)
    verifier = db.pgconn.encrypt_password(password.encode('ascii'), role.encode('ascii'),
                                          b'scram-sha-256').decode('ascii')
    db.execute(sql.SQL('ALTER ROLE {} LOGIN PASSWORD {}').format(
        sql.Identifier(role), sql.Literal(verifier)))
    return dict(port=db.info.port, database=db.info.dbname, password=password)


def _run(db, filename, *, setup=None, rollback=False):
    with db.transaction(force_rollback=rollback):
        if setup:
            db.execute(setup, prepare=False)
        db.execute((HERE / filename).read_text(encoding='utf-8'), prepare=False)


def _reject(db, filename, setup=None):
    try:
        _run(db, filename, setup=setup, rollback=True)
    except psycopg.errors.RaiseException:
        return
    raise AssertionError('unexpected acceptance in ' + filename)


def _migrate(owner, schema):
    archive.require(type(schema) is int and schema in (48, 49, 50, 51, 52), 'schema')
    versions = [n for n in range(1, 53) if n != 19]
    if (len(list(MIGRATIONS.glob('V*.sql'))) != len(versions)
            or len(list(MIGRATIONS.glob('R__*.sql'))) != 1):
        raise AssertionError('expected the V52 migration set')
    with owner.transaction():
        for version in versions:
            path, = MIGRATIONS.glob(f'V{version}__*.sql')
            if version <= schema:
                owner.execute(path.read_text(encoding='utf-8'), prepare=False)
        owner.execute((MIGRATIONS / 'R__native_screen_grant.sql').read_text(encoding='utf-8'),
                      prepare=False)
        # Only the history fields used by the installer are synthetic.
        owner.execute("""
            CREATE TABLE shareroom_pilot.flyway_schema_history (
                version varchar(50), success boolean NOT NULL
            );
        """, prepare=False)
        owner.execute("INSERT INTO shareroom_pilot.flyway_schema_history VALUES (%s, true)", (str(schema),))


def _source(connect, admin, version=49):
    _bootstrap_login(admin, 'sr_trial_admin')
    _bootstrap_login(admin, 'shareroom_migration')
    admin.execute("""
        ALTER ROLE sr_trial_admin CREATEROLE;
        CREATE ROLE sr_archive NOLOGIN;
        CREATE SCHEMA shareroom_pilot AUTHORIZATION postgres;
        REVOKE ALL ON SCHEMA shareroom_pilot FROM PUBLIC;
        GRANT USAGE ON SCHEMA shareroom_pilot TO sr_archive;
        GRANT USAGE ON SCHEMA shareroom_pilot TO sr_trial_admin WITH GRANT OPTION;
        GRANT USAGE, CREATE ON SCHEMA shareroom_pilot TO shareroom_migration;
        GRANT CREATE ON DATABASE cloud_a TO shareroom_migration;
        ALTER DATABASE cloud_a SET search_path = shareroom_pilot;
        SET search_path = shareroom_pilot;
    """, prepare=False)
    reader, grants = 'cloud-reader.sql', 'cloud-reader-grant.sql'
    with (connect('cloud_a', 'shareroom_migration') as owner,
          connect('cloud_a', 'sr_trial_admin') as installer):
        _migrate(owner, version)
        owner.execute("SELECT set_config('sr.cloud_schema', %s, false)", (str(version),))
        installer.execute("SELECT set_config('sr.cloud_schema', %s, false)", (str(version),))
        # fixtures.sql already wraps its two inserts in a transaction.
        owner.execute((HERE / 'fixtures.sql').read_text(encoding='utf-8'), prepare=False)
        admin.execute('REVOKE CREATE ON DATABASE cloud_a FROM shareroom_migration')
        _reject(admin, reader)
        if version >= 50:
            _reject(installer, reader, f"SET LOCAL sr.cloud_schema='{version - 1}'")
        _run(installer, reader, rollback=True)
        if admin.execute("SELECT to_regrole('sr_cloud_read') IS NOT NULL").fetchone()[0]:
            raise AssertionError('reader role survived rollback')
        _run(installer, reader)
        _reject(installer, reader)
        _reject(installer, grants)
        _reject(owner, grants, 'CREATE TABLE shareroom_pilot.drift (n integer)')
        _reject(owner, grants, 'GRANT SELECT ON shareroom_pilot.accounts TO sr_cloud_read')
        _reject(owner, grants, 'UPDATE shareroom_pilot.flyway_schema_history SET success=false')
        wrong = 48 if version == 49 else 49
        _reject(owner, grants, f"SET LOCAL sr.cloud_schema='{wrong}'")
        _reject(owner, grants, 'GRANT EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot TO sr_cloud_read')
        _run(owner, grants, rollback=True)
        if admin.execute("""
            SELECT has_table_privilege('sr_cloud_read','shareroom_pilot.accounts','SELECT')
        """).fetchone()[0]:
            raise AssertionError('reader privileges survived rollback')
        _run(owner, grants)
        _reject(owner, grants)
        counts = admin.execute("""
            SELECT count(*) FILTER (WHERE relkind='r' AND relpersistence='p'),
                   count(*) FILTER (WHERE relkind='S' AND relpersistence='p'),
                   count(*) FILTER (WHERE relpersistence='u')
            FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
             AND CASE relkind WHEN 'r' THEN has_table_privilege('sr_cloud_read',oid,'SELECT')
                              WHEN 'S' THEN has_sequence_privilege('sr_cloud_read',oid,'SELECT')
                              ELSE false END
        """).fetchone()
        if counts != (len(cipher_sync.table_names(version)), 13, 0):
            raise AssertionError('unexpected reader inventory')
        if version >= 50:
            owner.execute("SELECT set_config('sr.archive_schema', %s, false)", (str(version),))
            archive_grant = (HERE / 'backup-reader.sql').read_text(encoding='utf8')
            owner.execute(archive_grant.removeprefix('\\set ON_ERROR_STOP on\n'), prepare=False)
            if owner.execute("""SELECT count(*) FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
                    AND CASE relkind WHEN 'r' THEN has_table_privilege('sr_archive',oid,'SELECT')
                    WHEN 'S' THEN has_sequence_privilege('sr_archive',oid,'SELECT') ELSE false END"""
                    ).fetchone()[0] != counts[0] + 3 + 14:
                raise AssertionError('unexpected archive inventory')
    return _client(admin, 'sr_cloud_read')


def _sealed_snapshot(installer):
    # The store checks ownership, ACLs and persistence counts without reading B.
    with installer.transaction():
        installer.execute("""
            SET LOCAL createrole_self_grant = '';
            CREATE ROLE sr_snapshot_owner NOLOGIN NOINHERIT CONNECTION LIMIT 0;
            GRANT sr_snapshot_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
            CREATE SCHEMA shareroom_pilot AUTHORIZATION sr_snapshot_owner;
            SET LOCAL ROLE sr_snapshot_owner;
            REVOKE ALL ON SCHEMA shareroom_pilot FROM PUBLIC;
        """, prepare=False)
        for kind, total, persistent, suffix in [('TABLE', 120, 117, '(n integer)'),
                                                 ('SEQUENCE', 14, 13, '')]:
            for n in range(total):
                installer.execute(sql.SQL('CREATE {} {} shareroom_pilot.{} {}').format(
                    sql.SQL('' if n < persistent else 'UNLOGGED'), sql.SQL(kind),
                    sql.Identifier(f'{kind.lower()}_{n}'), sql.SQL(suffix)))
        installer.execute("""
            RESET ROLE;
            GRANT sr_snapshot_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
            DO $seal$
            BEGIN
                IF EXISTS (SELECT FROM pg_auth_members WHERE roleid='sr_snapshot_owner'::regrole
                           AND member=current_user::regrole AND grantor=current_user::regrole
                           AND NOT admin_option)
                THEN REVOKE sr_snapshot_owner FROM CURRENT_USER GRANTED BY CURRENT_USER; END IF;
            END
            $seal$;
        """, prepare=False)


def _target(connect, admin):
    _bootstrap_login(admin, 'sr_trial_admin')
    admin.execute('ALTER ROLE sr_trial_admin CREATEROLE')
    admin.execute('GRANT CREATE ON DATABASE offline_trial TO sr_trial_admin')
    with connect('offline_trial', 'sr_trial_admin') as installer:
        _sealed_snapshot(installer)
        _run(installer, 'cipher-store.sql')
        settings = """
            SELECT set_config('sr.cloud_seconds','86400',true),
                   set_config('sr.cloud_bytes','67108864',true)
        """
        with installer.transaction(force_rollback=True):
            _run(installer, 'cloud-store.sql')
            _run(installer, 'cloud-arm.sql', setup=settings)
            if installer.execute("""
                SELECT has_any_column_privilege('sr_cloud.parts','SELECT')
            """).fetchone()[0]:
                raise AssertionError('unexpected local payload access')
        admin.execute('GRANT pg_read_all_data TO sr_trial_admin')
        _run(installer, 'cloud-store.sql', rollback=True)
        if admin.execute("""
            SELECT to_regnamespace('sr_cloud') IS NOT NULL OR to_regrole('sr_cloud_writer') IS NOT NULL
        """).fetchone()[0]:
            raise AssertionError('cloud store survived rollback')
        _run(installer, 'cloud-store.sql')
        _reject(installer, 'cloud-store.sql')
        _reject(installer, 'cloud-arm.sql')
        for add, remove in [
            ('GRANT SELECT ON sr_cloud.parts TO sr_trial_admin',
             'REVOKE SELECT ON sr_cloud.parts FROM sr_trial_admin'),
            ('GRANT SELECT (payload) ON sr_cloud.parts TO sr_trial_admin',
             'REVOKE SELECT (payload) ON sr_cloud.parts FROM sr_trial_admin'),
            ('GRANT pg_write_all_data TO sr_trial_admin',
             'REVOKE pg_write_all_data FROM sr_trial_admin'),
            ('GRANT USAGE ON SCHEMA sr_cipher TO sr_cloud_writer',
             'REVOKE USAGE ON SCHEMA sr_cipher FROM sr_cloud_writer'),
        ]:
            admin.execute(add)
            _reject(installer, 'cloud-arm.sql', settings)
            admin.execute(remove)
        _run(installer, 'cloud-arm.sql', setup=settings)
        if installer.execute("""
            SELECT pg_has_role('pg_read_all_data','USAGE') AND
                   has_any_column_privilege('sr_cloud.parts','SELECT')
        """).fetchone() != (True,):
            raise AssertionError('managed reader not exercised')
        print('CLOUD_ADMIN_CHECK ordinary=true managed=true refusals=4 rollback=true',flush=True)
    return _client(admin, 'sr_cloud_writer')


@contextmanager
def lab(bin_dir, parent, *, version=49):
    """Yield A and B lab administrators and in-memory client settings only."""
    with cluster(bin_dir, parent) as source, cluster(bin_dir, parent) as target:
        with source() as db:
            db.execute('CREATE DATABASE cloud_a')
        with target() as db:
            db.execute('CREATE DATABASE offline_trial')
        with source('cloud_a') as a_admin, target('offline_trial') as b_admin:
            config = {'source': _source(source, a_admin, version), 'target': _target(target, b_admin),
                      'schema': version}
            yield a_admin, b_admin, config


def _definitions(schema, bin_dir, parent):
    """Dump trusted migrations from the isolated schema builder, never the remote receipt."""
    binaries = Path(bin_dir).resolve(strict=True)
    tool = binaries / ('pg_dump.exe' if os.name == 'nt' else 'pg_dump')
    if os.name == 'nt' and not tool.is_file():
        # Embedded PG17 server distributions can omit the client binaries.
        tool = binaries.parents[1] / 'Recovery/bin/pg_dump.exe'
    archive.require(tool.is_file(), 'pg-dump-missing')
    env = archive.clean_env()
    env['PATH'] = str(tool.parent) + os.pathsep + (
        str(Path(env['SystemRoot']) / 'System32') if os.name == 'nt' else os.defpath)

    def dump(*args):
        return subprocess.run([str(tool), *args], env=env, cwd=folder,
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
                              stderr=subprocess.DEVNULL, timeout=30, check=True,
                              creationflags=getattr(subprocess, 'CREATE_NO_WINDOW', 0)).stdout

    with tempfile.TemporaryDirectory(dir=Path(parent).resolve(strict=True)) as folder:
        archive.require(re.match(rb'pg_dump \(PostgreSQL\) 17[. ]', dump('--version')), 'pg-dump-version')
        schema.execute("""
            CREATE ROLE sr_lab_schema NOLOGIN NOINHERIT CONNECTION LIMIT 1;
            GRANT USAGE ON SCHEMA shareroom_pilot TO sr_lab_schema;
            GRANT SELECT ON ALL TABLES IN SCHEMA shareroom_pilot TO sr_lab_schema;
            GRANT SELECT ON ALL SEQUENCES IN SCHEMA shareroom_pilot TO sr_lab_schema;
        """, prepare=False)
        login = _client(schema, 'sr_lab_schema')
        pgpass = Path(folder) / 'pgpass'
        with os.fdopen(os.open(pgpass, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), 'wb') as f:
            f.write(f"127.0.0.1:{login['port']}:sr_schema:sr_lab_schema:{login['password']}\n".encode('ascii'))
        env.update(PGPASSFILE=str(pgpass), PGSSLMODE='disable', PGGSSENCMODE='disable',
                   PGREQUIREAUTH='scram-sha-256', PGCONNECT_TIMEOUT='5')
        sections = []
        for section in ('pre-data', 'post-data'):
            ddl = dump('--host=127.0.0.1', '--port=' + str(login['port']), '--dbname=sr_schema',
                       '--username=sr_lab_schema', '--no-password', '--format=plain',
                       '--schema-only', '--schema=shareroom_pilot', '--section=' + section,
                       '--strict-names', '--no-owner', '--no-privileges', '--no-tablespaces',
                       '--no-publications', '--no-subscriptions', '--lock-wait-timeout=5s')
            ddl = re.sub(rb'(?m)^\\(?:un)?restrict [A-Za-z0-9]+\r?$', b'', ddl)
            archive.require(not any(line.strip().startswith(b'\\') for line in ddl.splitlines()), 'ddl')
            sections.append(ddl.decode('utf-8'))
        schema.execute('ALTER ROLE sr_lab_schema NOLOGIN PASSWORD NULL')
        return sections


def replay(receipt, bin_dir, parent, *, service=None):
    """Restore synthetic plaintext COPY into an empty third lab and verify post-data."""
    start = time.monotonic()
    meta, tables = receipt
    with cluster(bin_dir, parent) as connect:
        with connect() as admin:
            admin.execute('CREATE DATABASE sr_schema')
            admin.execute('CREATE DATABASE sr_replay')
        with connect('sr_schema') as builder:
            builder.execute('CREATE SCHEMA shareroom_pilot')
            builder.execute('SET search_path=shareroom_pilot')
            _migrate(builder, meta.get('schema', 48))
            pre, post = _definitions(builder, bin_dir, parent)
        with connect('sr_replay') as db:
            # Direct pg_dump --schema includes CREATE SCHEMA in pre-data.
            db.execute(pre, prepare=False)
            cipher_sync.replay(db, meta, tables)
            with db.transaction():
                db.execute(post, prepare=False)
                db.execute('REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot FROM PUBLIC')
                db.execute(cipher_sync.SETTINGS, prepare=False)
                archive.require(cipher_sync.catalog(db, meta.get('schema', 48)) == meta['shape']
                                and cipher_sync.fingerprint(db, meta.get('schema', 48)) == meta['data']
                                and cipher_sync.sequences(db) == meta['seq'], 'post-data')
                archive.require(db.execute("""
                    SELECT NOT EXISTS (SELECT FROM pg_constraint
                             WHERE connamespace='shareroom_pilot'::regnamespace AND NOT convalidated)
                      AND NOT EXISTS (SELECT FROM pg_index i JOIN pg_class c ON c.oid=i.indrelid
                             WHERE c.relnamespace='shareroom_pilot'::regnamespace
                               AND NOT (i.indisvalid AND i.indisready))
                      AND EXISTS (SELECT FROM pg_trigger
                             WHERE tgrelid='shareroom_pilot.friendships'::regclass
                               AND tgname='notify_friendship' AND tgenabled='O')
                """).fetchone() == (True,), 'post-data-constraints')
                volatile = cipher_sync.EXPECTED[b'TABLE'] - cipher_sync.EXPECTED[b'TABLE DATA']
                for name in volatile:
                    query = sql.SQL('SELECT NOT EXISTS(TABLE {})').format(
                        sql.Identifier('shareroom_pilot', name.decode('ascii')))
                    archive.require(db.execute(query).fetchone()[0], 'volatile')
            verified_seconds = round(time.monotonic() - start, 3)
            if service is not None:
                service_result = service(db, parent)
    result = dict(matchedTables=len(tables), matchedSequences=len(meta['seq']),
                  volatileEmpty=len(volatile), postData=True, cleanup=True)
    elapsed = round(time.monotonic() - start, 3)
    if service is not None:
        result.update(verifiedSeconds=verified_seconds, serviceResult=service_result,
                      rehearsalSeconds=elapsed)
    else:
        result['restoredSeconds'] = elapsed
    return result
