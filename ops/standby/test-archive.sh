#!/usr/bin/env bash
# Source after bootstrap-test.sh and pga < ops/standby/fixtures.sql in Ubuntu CI.
# This subshell owns its disposable third server and leaves the A/B EXIT trap intact.
(
    set +x
    set -euo pipefail
    step=setup
    image=''
    client=''
    cleanup_archive() {
        local status=$?
        if [[ -n $client ]]; then
            docker rm -fv "$client" >/dev/null || status=1
        fi
        if [[ -n $image ]]; then
            docker image rm "$image" >/dev/null || status=1
        fi
        if (( status != 0 )); then
            printf 'ARCHIVE_DRILL {"status":"failed","step":"%s"}\n' "$step"
            exit 1
        fi
        printf 'ARCHIVE_DRILL {"status":"ok","bytes":%s,"ledgerBytes":%s,"readOnlyFixture":true,"wrongKeyRejected":true,"tamperRejected":true,"incompleteRejected":true,"restored":true,"productionAcceptance":"unassessed"}\n' "$bytes" "$ledger_bytes"
    }
    trap cleanup_archive EXIT
    [[ ${LAB_PASSWORD:-} =~ ^[0-9a-f]{64}$ && ${LAB_NET:-} =~ ^sr-lab-[0-9a-f]{20}-net$ ]]
    [[ $(docker network inspect -f '{{.Internal}}' "$LAB_NET") == true ]]

    # The build receives just this Dockerfile. No lab mounts, keys or database access.
    step=reader
    # The lab applies SQL directly. The stub exercises inventory and the V49
    # marker, not Flyway execution, full history or checksum validation.
    pga -U shareroom_migration -c "CREATE TABLE flyway_schema_history(version varchar(50), success boolean NOT NULL);
        INSERT INTO flyway_schema_history VALUES ('49',true)"
    pga -c "CREATE ROLE sr_archive NOLOGIN; GRANT USAGE ON SCHEMA shareroom_pilot TO sr_archive"
    refuse_reader() {
        if pga -U shareroom_migration < ops/standby/backup-reader.sql; then exit 1; fi
        [[ $(pga -c "SELECT NOT has_table_privilege('sr_archive','personal_tasks','SELECT')") == t ]]
    }
    pga -U shareroom_migration -c 'ALTER TABLE write_requests RENAME TO other_requests'
    refuse_reader
    pga -U shareroom_migration -c 'ALTER TABLE other_requests RENAME TO write_requests'
    pga -U shareroom_migration -c 'CREATE SEQUENCE unrelated_seq'
    refuse_reader
    pga -U shareroom_migration -c 'DROP SEQUENCE unrelated_seq'
    pga -U shareroom_migration -c 'GRANT SELECT ON accounts TO sr_archive WITH GRANT OPTION'
    refuse_reader
    pga -U shareroom_migration -c 'REVOKE SELECT ON accounts FROM sr_archive'
    fn='sync_pilot_web_incident(uuid,timestamptz,timestamptz,bigint,boolean)'
    pga -U shareroom_migration -c "GRANT EXECUTE ON FUNCTION $fn TO sr_archive"
    refuse_reader
    pga -U shareroom_migration -c "REVOKE EXECUTE ON FUNCTION $fn FROM sr_archive"
    pga -U shareroom_migration -c 'GRANT USAGE ON SEQUENCE team_notice_generation TO sr_archive'
    refuse_reader
    pga -U shareroom_migration -c 'REVOKE USAGE ON SEQUENCE team_notice_generation FROM sr_archive'
    pga -U shareroom_migration -c 'GRANT UPDATE ON personal_tasks TO sr_archive'
    refuse_reader
    pga -U shareroom_migration -c 'REVOKE UPDATE ON personal_tasks FROM sr_archive'
    if pga < ops/standby/backup-reader.sql; then exit 1; fi
    pga -U shareroom_migration < ops/standby/backup-reader.sql
    reads=$(pga -c "SELECT count(*) FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
        AND CASE relkind WHEN 'r' THEN has_table_privilege('sr_archive',oid,'SELECT')
                         WHEN 'S' THEN has_sequence_privilege('sr_archive',oid,'SELECT') ELSE false END")
    [[ $reads == 134 ]]
    printf 'READER_CHECK {"refused":7,"selectObjects":%s}\n' "$reads"
    printf "ALTER ROLE sr_archive LOGIN PASSWORD '%s';\n" "$LAB_PASSWORD" | pga
    pga -c "INSERT INTO data_export_revocations VALUES ('00000000-0000-4000-8000-000000000009',now())"
    [[ $(pga -c "SELECT NOT has_table_privilege('sr_archive','personal_tasks','INSERT,UPDATE,DELETE')") == t ]]
    step=build
    image="sr-archive-$(openssl rand -hex 10)"
    docker build --quiet --tag "$image" - >/dev/null <<'DOCKERFILE'
FROM postgres:17.12
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 age python3-psycopg python3-cryptography && apt-get clean
DOCKERFILE

    # No published ports. Only the new server's own loopback accepts TCP.
    step=server
    client=$(POSTGRES_PASSWORD="$(openssl rand -hex 32)" docker create \
        --network "$LAB_NET" --tmpfs /tmp:rw,noexec,nosuid,nodev,mode=1777 \
        --mount "type=bind,source=$PWD/ops/standby/archive.py,target=/lab/ops/standby/archive.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/test_cipher_sync.py,target=/lab/ops/standby/test_cipher_sync.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/cipher_sync.py,target=/lab/ops/standby/cipher_sync.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/restore_cipher.py,target=/lab/ops/standby/restore_cipher.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/sync_lab.py,target=/lab/ops/standby/sync_lab.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/switch_trial.py,target=/lab/ops/standby/switch_trial.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/stage_snapshot.py,target=/lab/ops/standby/stage_snapshot.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/layout.sql,target=/lab/ops/standby/layout.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/connection_policy.py,target=/lab/ops/standby/connection_policy.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/stage-start.sql,target=/lab/ops/standby/stage-start.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/stage-finish.sql,target=/lab/ops/standby/stage-finish.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/offline-start.sql,target=/lab/ops/standby/offline-start.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/offline-finish.sql,target=/lab/ops/standby/offline-finish.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/offline_snapshot.py,target=/lab/ops/standby/offline_snapshot.py,readonly" \
        --env POSTGRES_DB=archive_restore --env POSTGRES_PASSWORD \
        --env POSTGRES_HOST_AUTH_METHOD=scram-sha-256 \
        --env 'POSTGRES_INITDB_ARGS=--auth-local=trust --auth-host=scram-sha-256' \
        "$image" -c listen_addresses=127.0.0.1 -c log_min_error_statement=panic)
    docker start "$client" >/dev/null
    ready=0
    for attempt in {1..60}; do
        if docker exec "$client" pg_isready -q -h 127.0.0.1 -U postgres -d archive_restore; then
            ready=1
            break
        fi
        sleep 1
    done
    [[ $ready == 1 ]]

    step=keys
    private=$(docker exec -u postgres "$client" mktemp -d /tmp/archive.XXXXXXXX)
    run_archive() {
        docker exec -u postgres -i -w "$private" "$client" "$@"
    }
    # All connection files, identities, encrypted bundles and manifests stay in tmpfs.
    printf 'primary:5432:shareroom:sr_archive:%s\n' "$LAB_PASSWORD" |
        run_archive bash -ec 'umask 077; cat > pgpass'
    run_archive bash -euo pipefail -s <<'KEYS'
umask 077
printf '%s\n' '[lab]' host=primary port=5432 dbname=shareroom user=sr_archive sslmode=disable > service
mkdir vault
age-keygen -o identity
age-keygen -o unrelated
age-keygen -y identity > recipient
KEYS

    step=create
    run_archive bash -euo pipefail -s <<'CREATE'
umask 077
export PGSERVICE=lab PGSERVICEFILE="$PWD/service" PGPASSFILE="$PWD/pgpass"
create() {
    # The disposable internal Docker network has no Supabase endpoint. Replace
    # just the profile validator here. Production has no test mode.
    python3 -I -B - create --store "$PWD/vault" \
        --recipient-file "$PWD/recipient" --max-bytes 16777216 "$@" <<'PY'
import sys
from unittest.mock import patch
sys.path.insert(0, '/lab/ops/standby')
import archive

def local_only(path, service):
    if service != 'lab' or path.read_bytes() != (
            b'[lab]\nhost=primary\nport=5432\ndbname=shareroom\nuser=sr_archive\nsslmode=disable\n'):
        raise ValueError()

with patch('connection_policy.validate', side_effect=local_only) as validator:
    result = archive.main()
    validator.assert_called_once()
    sys.exit(result)
PY
}
create > full.json
create --ledgers-only > ledgers.json
# This is a parsable, encrypted custom dump with a matching digest. Its
# personal_tasks definition is present but the data section is absent.
mkdir vault/backup-incomplete
pg_dump -w -Fc -B -n shareroom_pilot --no-unlogged-table-data --no-privileges \
    --exclude-table-data=shareroom_pilot.personal_tasks |
    age -R recipient > vault/backup-incomplete/archive.age
(cd vault/backup-incomplete && sha256sum archive.age > SHA256SUMS)
unlink pgpass
unlink service
CREATE

    # No access to either A or B while inspecting and restoring the bundles.
    step=isolate
    docker network disconnect "$LAB_NET" "$client"
    [[ $(docker inspect -f '{{len .NetworkSettings.Networks}}' "$client") == 0 ]]
    step=verify
    run_archive python3 -I -B - <<'VERIFY'
import hashlib
import json
from pathlib import Path
import subprocess
import sys

root = Path.cwd()
store = root / 'vault'
incomplete = store / 'backup-incomplete'
full, = set(store.glob('backup-*')) - {incomplete}
ledger, = store.glob('ledgers-*')

def verify(bundle, key='identity', reject=False):
    command = [sys.executable, '-I', '-B', '/lab/ops/standby/archive.py', 'verify',
               '--bundle', str(bundle), '--identity', str(root / key)]
    if bundle == ledger:
        command.append('--ledgers-only')
    result = subprocess.run(command, capture_output=True, timeout=90)
    assert result.returncode == (1 if reject else 0)
    info = json.loads(result.stderr if reject else result.stdout)
    assert info['action'] == 'verify' and info['status'] == ('failed' if reject else 'ok')
    return info

for name, bundle in [('full', full), ('ledgers', ledger)]:
    created = json.loads((root / (name + '.json')).read_bytes())
    assert created['action'] == 'create' and created['status'] == 'ok'
    assert {p.name for p in bundle.iterdir()} == {'archive.age', 'SHA256SUMS'}
    cipher = (bundle / 'archive.age').read_bytes()
    assert cipher.startswith(b'age-encryption.org/v1\n') and b'standby-v1' not in cipher
    assert created['bytes'] == len(cipher) == verify(bundle)['bytes']
    (root / (name + '.size')).write_text(str(len(cipher)), encoding='ascii')

assert verify(incomplete, reject=True)['reason'] == 'table-list'
assert verify(full, 'unrelated', reject=True)['reason'] in {'table-list', 'age', 'pg_restore'}
# Keep the good bundle intact. Also reject a changed last byte when the outer
# checksum has been recomputed, so a checksum mismatch cannot mask a broken decrypt.
copy = store / 'backup-damaged'
copy.mkdir(mode=0o700)
bad = bytearray((full / 'archive.age').read_bytes())
bad[-1] ^= 1
(copy / 'archive.age').write_bytes(bad)
manifest = copy / 'SHA256SUMS'
manifest.write_bytes((full / 'SHA256SUMS').read_bytes())
assert verify(copy, reject=True)['reason'] == 'checksum'
manifest.write_text(hashlib.sha256(bad).hexdigest() + '  archive.age\n', encoding='ascii')
assert verify(copy, reject=True)['reason'] in {'table-list', 'age', 'pg_restore'}
assert verify(full)['bytes'] == len(bad)
(root / 'verified').write_text(str(full / 'archive.age'), encoding='ascii')
VERIFY
    bytes=$(run_archive cat full.size)
    ledger_bytes=$(run_archive cat ledgers.size)
    [[ $bytes =~ ^[1-9][0-9]*$ && $ledger_bytes =~ ^[1-9][0-9]*$ ]]

    step=restore-owner
    restore_psql=(psql -X -w -qAt -v ON_ERROR_STOP=1 -h /var/run/postgresql -U postgres)
    restore_query() {
        run_archive "${restore_psql[@]}" -d archive_restore -c "$1"
    }
    apply_guard() {
        run_archive "${restore_psql[@]}" -d "$1" -c 'SET ROLE restore_owner' -f - \
            < ops/standby/restore-privileges.sql
    }
    restore_query 'CREATE ROLE restore_owner NOLOGIN; CREATE ROLE restore_probe NOLOGIN;
                   GRANT CREATE ON DATABASE archive_restore TO restore_owner'
    step=restore
    run_archive bash -euo pipefail -s <<'RESTORE'
age -d -i identity "$(cat verified)" |
    pg_restore --no-password --no-owner --no-privileges --exit-on-error --single-transaction \
        -h /var/run/postgresql -U postgres --role=restore_owner -d archive_restore
RESTORE
    step=restore-default
    target="shareroom_pilot.$fn"
    probe="SELECT has_function_privilege('restore_probe','$target','EXECUTE')"
    [[ $(restore_query "$probe") == t ]]
    step=restore-refuse
    if apply_guard postgres; then exit 1; fi
    if run_archive "${restore_psql[@]}" -d archive_restore -f - < ops/standby/restore-privileges.sql; then exit 1; fi
    restore_query "SET ROLE restore_owner; ALTER FUNCTION $target RESET search_path"
    if apply_guard archive_restore; then exit 1; fi
    restore_query "SET ROLE restore_owner;
        ALTER FUNCTION $target SET search_path TO pg_catalog, shareroom_pilot, pg_temp;
        GRANT EXECUTE ON FUNCTION $target TO restore_probe"
    if apply_guard archive_restore; then exit 1; fi
    restore_query "SET ROLE restore_owner; REVOKE EXECUTE ON FUNCTION $target FROM restore_probe"
    [[ $(restore_query "$probe") == t ]]  # unexpected grant rolled back the PUBLIC revoke
    step=restore-restrict
    apply_guard archive_restore
    apply_guard archive_restore
    [[ $(restore_query "$probe") == f ]]
    printf 'RESTORE_ACL_CHECK {"defaultExecute":true,"refused":4,"rollback":true,"reapplied":true,"probeExecute":false}\n'
    check_sample() {
        local restored
        restored=$(run_archive "${restore_psql[@]}" -d "$1" -v expected_db="$1" <<'SQL'
SET search_path = shareroom_pilot;
SELECT current_database() = :'expected_db'
   AND (SELECT count(*) = 120 FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='r')
   AND (SELECT count(*) = 1 FROM flyway_schema_history WHERE version='49' AND success)
   AND (SELECT count(*) = 1 FROM accounts)
   AND (SELECT count(*) = 1 FROM personal_tasks)
   AND (SELECT count(*) = 1 FROM data_export_revocations)
   AND EXISTS (SELECT FROM accounts a JOIN personal_tasks t ON a.id=t.owner_id
               WHERE a.id='00000000-0000-4000-8000-000000000001'
                 AND t.id='00000000-0000-4000-8000-000000000002'
                 AND t.title='standby-v1' AND t.version=1)
   AND EXISTS (SELECT FROM pg_trigger WHERE tgrelid='friendships'::regclass
                   AND tgname='notify_friendship' AND tgenabled='O')
   AND NOT EXISTS (SELECT FROM native_screen_grants);
SQL
        )
        [[ $restored == t ]]
    }
    step=sample
    check_sample archive_restore

    # A separate target in the same network-disconnected client. The loader
    # never receives a database CREATE grant or access to the primary.
    step=stage-setup
    restore_query 'CREATE ROLE sr_stage_load LOGIN NOINHERIT CONNECTION LIMIT 1'
    restore_query 'CREATE DATABASE standby_trial'
    trial_query() {
        run_archive "${restore_psql[@]}" -d standby_trial -c "$1"
    }
    trial_query 'CREATE SCHEMA shareroom_pilot AUTHORIZATION sr_stage_load;
                 REVOKE ALL ON SCHEMA shareroom_pilot FROM PUBLIC'
    stage_psql() {
        run_archive psql -X -w -qAt -v ON_ERROR_STOP=1 -h /var/run/postgresql \
            -U "$1" -d standby_trial -v sr_target_db="$2" -f /lab/ops/standby/stage-start.sql "${@:3}"
    }
    # ON_ERROR_STOP returns 3 for script errors. Never count a connection or
    # missing-file failure as a successful rejection.
    expect_stage_refusal() {
        local rc=0
        "$@" >/dev/null || rc=$?
        [[ $rc == 3 ]]
    }
    step=stage-role
    expect_stage_refusal stage_psql postgres standby_trial
    step=stage-database
    expect_stage_refusal stage_psql sr_stage_load archive_restore
    step=stage-grant
    trial_query 'GRANT USAGE ON SCHEMA shareroom_pilot TO restore_probe'
    expect_stage_refusal stage_psql sr_stage_load standby_trial
    trial_query 'REVOKE USAGE ON SCHEMA shareroom_pilot FROM restore_probe'
    step=stage-occupied
    trial_query 'SET ROLE sr_stage_load; CREATE TABLE shareroom_pilot.occupied(id integer)'
    expect_stage_refusal stage_psql sr_stage_load standby_trial
    trial_query 'SET ROLE sr_stage_load; DROP TABLE shareroom_pilot.occupied'
    step=stage-eof
    partial='CREATE TABLE shareroom_pilot.partial_load(id integer)'
    absent="SELECT to_regclass('shareroom_pilot.partial_load') IS NULL"
    # psql exits successfully at EOF. Check that DDL was visible inside the
    # transaction and rolled back when the client exited before the trailer.
    in_session=$(stage_psql sr_stage_load standby_trial -c "$partial" -c "$absent" | tail -n 1)
    [[ $in_session == f && $(trial_query "$absent") == t ]]
    step=stage-incomplete
    expect_stage_refusal stage_psql sr_stage_load standby_trial -c "$partial" \
        -f /lab/ops/standby/stage-finish.sql
    [[ $(trial_query "$absent") == t ]]

    stage_transfer() {
        run_archive timeout 75 python3 -I -B - "$1" <<'STAGE'
from pathlib import Path
import sys
sys.path.insert(0,'/lab/ops/standby')
import archive, stage_snapshot
bundle = Path(Path('verified').read_text()).parent
identity = Path.cwd() / 'identity'
archive.verify(bundle, identity)
env = dict(archive.clean_env(), PGUSER='sr_stage_load', PGHOST='/var/run/postgresql')
stage_snapshot.transfer(bundle, identity, env, 'standby_trial', apply=sys.argv[1]=='stage')
STAGE
    }
    step=stage-rehearse
    stage_transfer rehearse
    [[ $(trial_query "SELECT to_regclass('shareroom_pilot.accounts') IS NULL") == t ]]
    step=stage-restore
    stage_transfer stage
    step=stage-sample
    check_sample standby_trial
    [[ $(trial_query "$probe") == f ]]
    step=stage-replay
    expect_stage_refusal stage_psql sr_stage_load standby_trial
    check_sample standby_trial
    printf 'STAGE_CHECK {"refused":6,"eofRollback":true,"incompleteRollback":true,"rehearsalRollback":true,"probeExecute":false,"restored":true,"replayRejected":true,"productionAcceptance":"unassessed"}\n'

    # The offline transfer creates both owner and schema inside its transaction.
    # Use a non-superuser on a separate DB owned by postgres, still disconnected.
    step=offline-setup
    restore_query 'CREATE ROLE sr_trial_admin LOGIN NOSUPERUSER CREATEROLE'
    restore_query 'CREATE DATABASE offline_trial OWNER postgres'
    restore_query 'GRANT CREATE ON DATABASE offline_trial TO sr_trial_admin'
    offline_query() {
        run_archive "${restore_psql[@]}" -d offline_trial -c "$1"
    }
    offline_psql() {
        run_archive psql -X -w -qAt -v ON_ERROR_STOP=1 -h /var/run/postgresql \
            -U "$1" -d offline_trial -v sr_target_db="$2" -f /lab/ops/standby/offline-start.sql "${@:3}"
    }
    check_offline_empty() {
        [[ $(offline_query "SELECT to_regnamespace('shareroom_pilot') IS NULL
                                   AND to_regrole('sr_snapshot_owner') IS NULL") == t ]]
    }
    step=offline-role
    expect_stage_refusal offline_psql sr_stage_load offline_trial
    step=offline-database
    expect_stage_refusal offline_psql sr_trial_admin standby_trial
    step=offline-existing-schema
    offline_query 'CREATE SCHEMA shareroom_pilot'
    expect_stage_refusal offline_psql sr_trial_admin offline_trial
    offline_query 'DROP SCHEMA shareroom_pilot'
    step=offline-existing-role
    offline_query 'CREATE ROLE sr_snapshot_owner NOLOGIN'
    expect_stage_refusal offline_psql sr_trial_admin offline_trial
    offline_query 'DROP ROLE sr_snapshot_owner'
    step=offline-eof
    in_session=$(offline_psql sr_trial_admin offline_trial -c "$partial" \
        -c "SELECT current_user='sr_snapshot_owner' AND to_regclass('shareroom_pilot.partial_load') IS NOT NULL" | tail -n 1)
    [[ $in_session == t ]]
    check_offline_empty
    step=offline-incomplete
    expect_stage_refusal offline_psql sr_trial_admin offline_trial -v sr_apply=1 -c "$partial" \
        -f /lab/ops/standby/offline-finish.sql
    check_offline_empty

    offline_transfer() {
        run_archive timeout 100 python3 -I -B - "$1" <<'OFFLINE'
from pathlib import Path
import sys
sys.path.insert(0, '/lab/ops/standby')
import archive, offline_snapshot
bundle = Path(Path('verified').read_text()).parent
identity = Path.cwd() / 'identity'
archive.verify(bundle, identity)
env = dict(archive.clean_env(), PGUSER='sr_trial_admin', PGHOST='/var/run/postgresql')
offline_snapshot.transfer(bundle, identity, env, 'offline_trial', apply=sys.argv[1]=='stage')
OFFLINE
    }
    step=offline-rehearse
    offline_transfer rehearse
    check_offline_empty
    step=offline-restore
    offline_transfer stage
    step=offline-owner
    # CREATEROLE can retain ADMIN OPTION. It must not confer SET or inherited access.
    [[ $(offline_query "SELECT NOT r.rolcanlogin AND n.nspowner=r.oid
        AND NOT pg_has_role('sr_trial_admin',r.oid,'SET')
        AND NOT pg_has_role('sr_trial_admin',r.oid,'USAGE')
        AND NOT has_schema_privilege('sr_trial_admin',n.oid,'USAGE,CREATE')
        FROM pg_roles r, pg_namespace n
        WHERE r.rolname='sr_snapshot_owner' AND n.nspname='shareroom_pilot'") == t ]]
    step=offline-sample
    check_sample offline_trial
    [[ $(offline_query "$probe") == f ]]
    step=offline-replay
    expect_stage_refusal offline_psql sr_trial_admin offline_trial
    check_sample offline_trial
    printf 'OFFLINE_CHECK {"refused":6,"eofRollback":true,"incompleteRollback":true,"rehearsalRollback":true,"ownerNoLogin":true,"adminSetOrInherit":false,"probeExecute":false,"restored":true,"replayRejected":true,"productionAcceptance":"unassessed"}\n'

    # The store installer receives neither a password nor access to the snapshot.
    # Feed the same SQL on stdin under the non-superuser that sealed offline_trial.
    cipher_install() {
        run_archive psql -X -w -qAt -v ON_ERROR_STOP=1 -h /var/run/postgresql \
            -U "$1" -d offline_trial -c 'BEGIN' -f - \
            -c "SELECT to_regnamespace('sr_cipher') IS NOT NULL
                AND to_regrole('sr_cipher_owner') IS NOT NULL AND to_regrole('sr_cipher_sync') IS NOT NULL" \
            -c "$2" < ops/standby/cipher-store.sql
    }
    step=cipher-refuse
    expect_stage_refusal cipher_install postgres COMMIT
    offline_query 'GRANT USAGE ON SCHEMA shareroom_pilot TO restore_probe'
    expect_stage_refusal cipher_install sr_trial_admin COMMIT
    offline_query 'REVOKE USAGE ON SCHEMA shareroom_pilot FROM restore_probe'
    step=cipher-rollback
    [[ $(cipher_install sr_trial_admin ROLLBACK) == t ]]
    [[ $(offline_query "SELECT to_regnamespace('sr_cipher') IS NULL
        AND to_regrole('sr_cipher_owner') IS NULL AND to_regrole('sr_cipher_sync') IS NULL") == t ]]
    step=cipher-install
    [[ $(cipher_install sr_trial_admin COMMIT) == t ]]
    step=cipher-membership
    [[ $(offline_query "SELECT count(*)=2 AND bool_and(
        NOT (r.rolcanlogin OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolinherit
             OR r.rolreplication OR r.rolbypassrls)
        AND r.rolconnlimit=CASE r.rolname WHEN 'sr_cipher_sync' THEN 1 ELSE 0 END
        AND NOT has_schema_privilege(r.oid,'shareroom_pilot','USAGE,CREATE')
        AND NOT pg_has_role('sr_trial_admin',r.oid,'SET')
        AND NOT pg_has_role('sr_trial_admin',r.oid,'USAGE')
        AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=r.oid)
        AND (SELECT count(*) FROM pg_auth_members WHERE roleid=r.oid)=1
        AND EXISTS (SELECT FROM pg_auth_members WHERE roleid=r.oid
                    AND member='sr_trial_admin'::regrole AND admin_option AND NOT (set_option OR inherit_option)))
        FROM pg_roles r WHERE r.rolname IN ('sr_cipher_owner','sr_cipher_sync')") == t ]]
    [[ $(offline_query "SELECT NOT has_schema_privilege('restore_probe','sr_cipher','USAGE,CREATE')
        AND NOT has_schema_privilege('sr_snapshot_owner','sr_cipher','USAGE,CREATE')
        AND NOT has_table_privilege('restore_probe','sr_cipher.parts','SELECT,INSERT,UPDATE,DELETE')") == t ]]
    step=cipher-upsert
    # Emulate the client without enabling LOGIN. SET SESSION AUTHORIZATION also
    # removes the original session user's ability to SET ROLE during the checks.
    run_archive "${restore_psql[@]}" -d offline_trial <<'SQL'
SET SESSION AUTHORIZATION sr_cipher_sync;
INSERT INTO sr_cipher.parts VALUES ('_', 'x'), (repeat('x',63), repeat('x',16777216)::bytea);
INSERT INTO sr_cipher.parts VALUES ('_', 'updated')
    ON CONFLICT (name) DO UPDATE SET payload=excluded.payload;
DO $check$
DECLARE
    command text;
    bad_name text;
    bad_length integer;
BEGIN
    IF current_user <> 'sr_cipher_sync' OR session_user <> current_user
       OR NOT EXISTS (SELECT FROM sr_cipher.parts WHERE name='_' AND payload='updated'::bytea)
       OR NOT EXISTS (SELECT FROM sr_cipher.parts WHERE name=repeat('x',63) AND octet_length(payload)=16777216)
    THEN RAISE EXCEPTION 'cipher upsert or inclusive bounds failed'; END IF;
    FOREACH command IN ARRAY ARRAY[
        'SELECT * FROM shareroom_pilot.accounts',
        'UPDATE sr_cipher.parts SET name=''changed'' WHERE name=''_''',
        'DELETE FROM sr_cipher.parts',
        'TRUNCATE sr_cipher.parts',
        'CREATE TABLE sr_cipher.unexpected(id int)'
    ] LOOP
        BEGIN
            EXECUTE command;
            RAISE EXCEPTION 'unauthorized operation succeeded';
        EXCEPTION WHEN insufficient_privilege THEN NULL;
        END;
    END LOOP;
    FOREACH bad_name IN ARRAY ARRAY['', '0name', 'Name', 'bad-name', repeat('a',64)] LOOP
        BEGIN
            INSERT INTO sr_cipher.parts VALUES (bad_name, 'x');
            RAISE EXCEPTION 'invalid name accepted';
        EXCEPTION WHEN check_violation THEN NULL;
        END;
    END LOOP;
    FOREACH bad_length IN ARRAY ARRAY[0,16777217] LOOP
        BEGIN
            INSERT INTO sr_cipher.parts VALUES ('invalid_size', repeat('x',bad_length)::bytea);
            RAISE EXCEPTION 'invalid payload length accepted';
        EXCEPTION WHEN check_violation THEN NULL;
        END;
    END LOOP;
END
$check$;
SQL
    step=cipher-replay
    expect_stage_refusal cipher_install sr_trial_admin COMMIT
    [[ $(offline_query "SELECT count(*)=2 AND bool_or(name='_' AND payload='updated'::bytea)
                        FROM sr_cipher.parts") == t ]]
    check_sample offline_trial
    printf 'CIPHER_STORE_CHECK {"installerRefusals":3,"rollback":true,"adminOnly":true,"rolesNoLogin":true,"upsert":true,"privilegeRefusals":5,"invalidNames":5,"invalidSizes":2,"replayRejected":true,"productionAcceptance":"unassessed"}\n'
    step=cipher-sync
    run_archive timeout 100 python3 -B /lab/ops/standby/test_cipher_sync.py /usr/lib/postgresql/17/bin
    step=cipher-replay-v49
    run_archive timeout 100 python3 -I -B - <<'REPLAY'
import sys, json
from pathlib import Path
sys.path.insert(0, '/lab/ops/standby')
import psycopg, cipher_sync as sync, restore_cipher
with psycopg.connect(host='/var/run/postgresql', dbname='archive_restore', user='postgres',
                     autocommit=True) as db, sync.transaction(db, read=True):
    meta = dict(schema=49, shape=sync.catalog(db, 49), data=sync.fingerprint(db), seq=sync.sequences(db))
    tables = {}
    for name in sync.TABLES:
        with db.cursor().copy(f'COPY {sync.NS}{name} TO STDOUT') as cp:
            tables[name] = b''.join(cp)
report = restore_cipher.restore((meta, tables), Path(Path('verified').read_text()).parent,
                                Path.cwd() / 'identity', '/usr/lib/postgresql/17/bin', Path.cwd())
print('CIPHER_REPLAY_CHECK', json.dumps(report))
REPLAY
    step=cleanup
) 2>/dev/null
