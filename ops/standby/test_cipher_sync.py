"""Run with dedicated PG17 binaries. No external connections or production material."""
import json
import os
from pathlib import Path
import sys
import tempfile
from unittest.mock import patch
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
        elif table == 'routine_days':
            definition = 'k int, data text, raw bytea, observed_at timestamptz, flag boolean'
        elif table == 'team_goals':
            definition = "k int, data text, derived text GENERATED ALWAYS AS (repeat('z',1000)) STORED"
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
            refused(lambda: cycle(None, schema=49), 'schema')
            refused(lambda: cycle(None, schema=50), 'schema')
            refused(lambda: cycle(None, max_seconds=0.00001), 'deadline')
            one = cycle(None)
            unchanged = cycle(one['head'])
            assert one['changed'] == 117 and unchanged['changed'] == 0
            pin = unchanged['head']
            assert pin != one['head'] and unchanged['snapshot'] > one['snapshot']
            with sync.transaction(a_reader, read=True):
                assert sync.packed_fingerprint(a_reader) == sync.fingerprint(a_reader)
            initial_inventory = sync.inventory(writer)
            assert sync.inventory_stamp(writer) == sync.expected_stamp(initial_inventory)
            for query in ("SELECT 'x'::bytea WHERE %s::text[] IS NOT NULL",
                          sync.PACKED.replace("SELECT 'accounts',", "SELECT 'wrong',", 1)):
                with patch.object(sync, 'PACKED', query):
                    refused(lambda: cycle(pin), 'tables')
            b.execute("INSERT INTO sr_cipher.parts VALUES ('extra', 'x'::bytea)")
            refused(lambda: cycle(pin), 'inventory')
            b.execute("DELETE FROM sr_cipher.parts WHERE name='extra'")
            b.execute("UPDATE sr_cipher.parts SET name='renamed' WHERE name='accounts'")
            refused(lambda: cycle(pin), 'inventory')
            account = b.execute("DELETE FROM sr_cipher.parts WHERE name='renamed' RETURNING payload").fetchone()[0]
            refused(lambda: cycle(pin), 'inventory')
            b.execute("INSERT INTO sr_cipher.parts VALUES ('accounts', %s)", (account,))
            for name, tag in (('accounts', 'inventory'), (sync.HEAD, 'unexpected-head')):
                flip = "UPDATE sr_cipher.parts SET payload=set_byte(payload,0,get_byte(payload,0)#1) WHERE name=%s"
                b.execute(flip, (name,))
                refused(lambda: cycle(pin), tag)
                b.execute(flip, (name,))
            with patch.object(sync, 'inventory_stamp',
                              side_effect=[sync.inventory_stamp(writer), (118, bytes(32))]):
                refused(lambda: cycle(pin), 'write-check')
            assert sync.inventory(writer) == initial_inventory
            refused(lambda: cycle(one['head']), 'unexpected-head')
            admin.execute("""DELETE FROM shareroom_pilot.personal_tasks;
                UPDATE shareroom_pilot.accounts SET k=9;
                INSERT INTO shareroom_pilot.write_requests VALUES (2, null, decode('00ff','hex'));
                SELECT nextval('shareroom_pilot.team_notice_generation')""")
            def before_copy(limit, reason):
                with patch.object(type(a_reader.cursor()), 'copy',
                                  side_effect=AssertionError('unexpected COPY')):
                    refused(lambda: cycle(pin, limit=limit), reason)
                assert sync.inventory(writer)[sync.HEAD][0] == pin

            before_copy(1, 'transfer-limit')
            # A small change can still make the complete restore exceed its limit.
            original_limit = sync.MAX_CLEAR
            admin.execute("INSERT INTO shareroom_pilot.routine_days (k,data) VALUES (9,repeat('x',18000))")
            admin.execute("""INSERT INTO shareroom_pilot.routine_days
                VALUES (0,'한글,' || chr(34) || chr(92) || chr(9) || chr(10) || chr(13),
                        decode('00ff','hex'),now(),false),(1,'',null,null,true)""")
            admin.execute("INSERT INTO shareroom_pilot.team_goals (k,data) VALUES (9,repeat('x',18000))")
            with sync.transaction(a_reader, read=True):
                assert sync.copy_floor(a_reader, []) == 0
                assert sync.copy_floor(a_reader, ['personal_tasks']) == 0
                assert sync.copy_floor(a_reader, ['flyway_schema_history']) == len(b'48\tt\n')
                assert sync.copy_floor(a_reader, ['team_goals']) == 18003
            try:
                sync.MAX_CLEAR = 32000
                # Neither new table alone exceeds 32,000. The sum must stop all COPY streams.
                before_copy(32000, 'transfer-limit')
                sync.MAX_CLEAR = original_limit
                admin.execute("TRUNCATE shareroom_pilot.team_goals")
                changed = ['accounts', 'personal_tasks', 'routine_days', 'write_requests']
                with sync.transaction(a_reader, read=True):
                    floor = sync.copy_floor(a_reader, changed)
                    actual = 0
                    for table in changed:
                        with a_reader.cursor().copy(f'COPY {sync.NS}{table} TO STDOUT') as cp:
                            actual += sum(len(row) for row in cp)
                assert 18000 <= floor < actual
                # Escaped text and NULLs can leave the floor below the actual size.
                refused(lambda: cycle(pin, limit=actual-1), 'transfer-limit')
                with_extra = cycle(pin, limit=actual)
                assert with_extra['clearBytes'] == actual
                assert with_extra['changed'] == 4
                pin = with_extra['head']
                admin.execute("INSERT INTO shareroom_pilot.team_goals (k,data) VALUES (9,repeat('x',18000))")
                sync.MAX_CLEAR = 32000
                before_copy(32000, 'aggregate-limit')
            finally:
                sync.MAX_CLEAR = original_limit
            admin.execute("TRUNCATE shareroom_pilot.routine_days, shareroom_pilot.team_goals")
            admin.execute("UPDATE shareroom_pilot.accounts SET k=10")
            admin.execute("INSERT INTO shareroom_pilot.write_requests VALUES (3,'new',null)")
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
            assert local.execute("SELECT count(*) FROM shareroom_pilot.accounts WHERE derived=20").fetchone() == (2,)
            assert local.execute('SELECT count(*) FROM shareroom_pilot.personal_tasks').fetchone() == (0,)
            refused(lambda: sync.replay(local, meta, data), 'empty')
            result = switch_trial.run(admin, b)
            print('CIPHER_SYNC_CHECK', json.dumps(dict(initial=117, unchanged=0, delta=3, replay=True,
                                                        refusals=20, wireRefusals=8, rejectedBeforeCopy=3,
                                                        copyFloor=floor, copyBytes=actual, switch=result)))


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as loc:
        test(Path(sys.argv[1]), Path(loc))
