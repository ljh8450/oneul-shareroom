"""Run with dedicated PG17 binaries. No external connections or production material."""
import json
import os
from pathlib import Path
import sys
import tempfile
from cryptography.exceptions import InvalidTag
from psycopg import sql
import archive
import cipher_sync as sync
import switch_trial
import sync_lab


def refused(action, tag):
    try:
        action()
    except archive.Refused as reason:
        if str(reason) == tag:
            return
        raise
    raise RuntimeError('expected refusal ' + tag)


def fixture(db):
    db.execute("CREATE SCHEMA shareroom_pilot")
    for table in sync.TABLES:
        if table == 'flyway_schema_history':
            definition = 'version text, success boolean'
        else:
            definition = ('k int, data text, raw bytea, '
                          'derived int GENERATED ALWAYS AS (k+10) STORED')
        db.execute(f'CREATE TABLE {sync.NS}{table} ({definition})')
    for name in sync.SEQUENCES:
        db.execute(f'CREATE SEQUENCE {sync.NS}{name}')


def test(binaries, parent):
    with sync_lab.cluster(binaries, parent) as connect:
        with connect() as admin:
            for name in ('sr_replay', 'offline_trial'):
                admin.execute(f'CREATE DATABASE {name}')
            b = connect('offline_trial')
            local = connect('sr_replay')
            fixture(admin)
            fixture(local)
            secret = admin.execute("SELECT rolpassword FROM pg_authid WHERE rolname='postgres'").fetchone()[0]
            for role in ('sr_archive', 'sr_cipher_sync'):
                admin.execute(sql.SQL('CREATE ROLE {} LOGIN NOINHERIT CONNECTION LIMIT 1 PASSWORD {}')
                              .format(sql.Identifier(role), sql.Literal(secret)))
            admin.execute("""GRANT USAGE ON SCHEMA shareroom_pilot TO sr_archive;
            GRANT SELECT ON ALL TABLES IN SCHEMA shareroom_pilot TO sr_archive;
            GRANT SELECT ON ALL SEQUENCES IN SCHEMA shareroom_pilot TO sr_archive;
            INSERT INTO shareroom_pilot.flyway_schema_history VALUES ('48',true);
            INSERT INTO shareroom_pilot.accounts SELECT 1,'한글'||chr(9)||chr(10),null FROM generate_series(1,2);
            INSERT INTO shareroom_pilot.personal_tasks VALUES (1,'delete',null)""")
            b.execute("""CREATE SCHEMA shareroom_pilot;
                CREATE ROLE sr_cipher_owner NOLOGIN; CREATE SCHEMA sr_cipher AUTHORIZATION sr_cipher_owner;
                SET ROLE sr_cipher_owner; CREATE TABLE sr_cipher.parts (name text PRIMARY KEY, payload bytea NOT NULL);
                GRANT USAGE ON SCHEMA sr_cipher TO sr_cipher_sync;
                GRANT SELECT, INSERT, UPDATE(payload) ON sr_cipher.parts TO sr_cipher_sync; RESET ROLE""")
            a_reader = connect(user='sr_archive')
            writer = connect('offline_trial', 'sr_cipher_sync')
            key = os.urandom(32)

            def cycle(pin, limit=1048576, **kwargs):
                return sync.capture(a_reader, writer, key, pin, limit, **kwargs)

            refused(lambda: sync.capture(a_reader, b, key, None, 100), 'destination')
            refused(lambda: cycle(None, max_seconds=0.00001), 'deadline')
            one = cycle(None)
            unchanged = cycle(one['head'])
            assert one['changed'] == 117 and unchanged['changed'] == 0
            pin = unchanged['head']
            refused(lambda: cycle(one['head']), 'unexpected-head')
            admin.execute("""DELETE FROM shareroom_pilot.personal_tasks;
                UPDATE shareroom_pilot.accounts SET k=9;
                INSERT INTO shareroom_pilot.write_requests VALUES (2, null, decode('00ff','hex'));
                SELECT nextval('shareroom_pilot.team_notice_generation')""")
            refused(lambda: cycle(pin, limit=1), 'transfer-limit')
            with b.transaction(force_rollback=True):
                b.execute("SELECT pg_advisory_xact_lock(226,252)")
                refused(lambda: cycle(pin), 'busy')
            last = cycle(pin)
            assert last['changed'] == 3
            admin.execute("ALTER TABLE shareroom_pilot.accounts ADD COLUMN extra integer")
            refused(lambda: cycle(last['head']), 'schema-clock')
            meta, data = sync.retrieve(writer, key, last['head'])
            assert meta['seq']['team_notice_generation'] == [1, True]
            try:
                sync.retrieve(writer, os.urandom(32), last['head'])
            except InvalidTag:
                pass
            else:
                raise RuntimeError('wrong key')
            b.execute("UPDATE sr_cipher.parts SET payload='x'::bytea WHERE name='accounts'")
            refused(lambda: sync.retrieve(writer, key, last['head']), 'inventory')
            sync.replay(local, meta, data)
            assert local.execute("SELECT count(*) FROM shareroom_pilot.accounts WHERE derived=19").fetchone() == (2,)
            assert local.execute('SELECT count(*) FROM shareroom_pilot.personal_tasks').fetchone() == (0,)
            refused(lambda: sync.replay(local, meta, data), 'empty')
            result = switch_trial.run(admin, b)
            print('CIPHER_SYNC_CHECK', json.dumps(dict(initial=117, unchanged=0, delta=3, replay=True,
                                                        refusals=9, switch=result)))


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as loc:
        test(Path(sys.argv[1]), Path(loc))
