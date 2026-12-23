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
    # The lab applies SQL directly. Use a table stub to exercise archive inventory
    # only. Never treat it as evidence of Flyway migration or checksum validation.
    pga -U shareroom_migration -c 'CREATE TABLE flyway_schema_history(lab_only boolean)'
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
RUN apt-get update && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends python3 age && apt-get clean
DOCKERFILE

    # No published ports. Only the new server's own loopback accepts TCP.
    step=server
    client=$(POSTGRES_PASSWORD="$(openssl rand -hex 32)" docker create \
        --network "$LAB_NET" --tmpfs /tmp:rw,noexec,nosuid,nodev,mode=1777 \
        --mount "type=bind,source=$PWD/ops/standby/archive.py,target=/lab/ops/standby/archive.py,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/layout.sql,target=/lab/ops/standby/layout.sql,readonly" \
        --mount "type=bind,source=$PWD/ops/standby/connection_policy.py,target=/lab/ops/standby/connection_policy.py,readonly" \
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
    step=sample
    restored=$(run_archive psql -X -qAt -v ON_ERROR_STOP=1 -h /var/run/postgresql \
        -U postgres -d archive_restore <<'SQL'
SET search_path = shareroom_pilot;
SELECT current_database() = 'archive_restore'
   AND (SELECT count(*) = 120 FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='r')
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
    step=cleanup
) 2>/dev/null
