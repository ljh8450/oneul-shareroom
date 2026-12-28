#!/usr/bin/env bash
# Source once from the repository root in a disposable Ubuntu CI step.
# . ./ops/standby/bootstrap-test.sh
# pga < ops/standby/fixtures.sql
# Never enable xtrace or print the container environment or subscription conninfo.
set +x
set -euo pipefail

_standby_tag="sr-lab-$(openssl rand -hex 10)"
LAB_NET="$_standby_tag-net"
PRIMARY="$_standby_tag-a"
STANDBY="$_standby_tag-b"
LAB_PASSWORD=$(openssl rand -hex 32)
export -n LAB_PASSWORD
_standby_ids=()
_standby_net_id=''

# Only remove objects created here, even if creation or startup fails halfway.
_standby_cleanup() {
    local id
    for id in "${_standby_ids[@]}"; do
        docker rm -fv "$id" >/dev/null 2>&1 || :
    done
    if [[ -n $_standby_net_id ]]; then
        docker network rm "$_standby_net_id" >/dev/null 2>&1 || :
    fi
    unset LAB_PASSWORD
}
trap _standby_cleanup EXIT

pga() {
    docker exec -i "$PRIMARY" psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d shareroom "$@"
}

pgb() {
    docker exec -i "$STANDBY" psql -X -qAt -v ON_ERROR_STOP=1 -U postgres -d shareroom "$@"
}

_standby_start() {
    local name=$1 alias=$2 id
    shift 2
    # The image receives the ephemeral password by environment, never in argv.
    # Socket access for docker exec only. All TCP rules, even loopback, use SCRAM.
    id=$(POSTGRES_PASSWORD="$LAB_PASSWORD" docker create \
        --name "$name" --network "$LAB_NET" --network-alias "$alias" \
        --env POSTGRES_USER=postgres --env POSTGRES_DB=shareroom --env POSTGRES_PASSWORD \
        --env POSTGRES_HOST_AUTH_METHOD=scram-sha-256 \
        --env 'POSTGRES_INITDB_ARGS=--auth-local=trust --auth-host=scram-sha-256' \
        postgres:17.12 -c password_encryption=scram-sha-256 \
        -c log_statement=none -c log_min_error_statement=panic "$@")
    _standby_ids+=("$id")
    docker start "$id" >/dev/null
}

_standby_migrations() {
    local root=backend/src/main/resources/db/migration version file
    local -a files
    local -a versions=("$root"/V*.sql) repeatable=("$root"/R__*.sql)
    # The legacy replication drill stays pinned to V49. test_cloud_study.py
    # exercises V50 to V52 against independent 120/124/125-table inventories.
    if [[ ${#versions[@]} != 51 || ${#repeatable[@]} != 1 || ! -s "$root/V50__study_together.sql" || ! -s "$root/V51__study_books.sql" || ! -s "$root/V52__study_goals.sql" ]]; then
        echo 'Review schema drift before running the V49 baseline drill' >&2
        return 1
    fi
    # Matches ShareroomApplicationTest.appliesFlywayMigrationsToAnEmptyDatabase.
    # V19 was never part of this history. No synthetic Flyway ledger is created.
    for version in {1..18} {20..49}; do
        files=("$root"/V"${version}"__*.sql)
        if [[ ${#files[@]} != 1 || ! -s ${files[0]} ]]; then
            echo "Expected exactly one migration for V$version" >&2
            return 1
        fi
        file=${files[0]}
        cat "$file"
        printf '\n'
    done
    cat "$root/R__native_screen_grant.sql"
}

_standby_prepare() {
    local name=$1 query=$2 ready=0 attempt
    # The init-only server opens a Unix socket. Wait for the final TCP listener.
    for attempt in {1..60}; do
        if docker exec "$name" pg_isready -q -h 127.0.0.1 -U postgres -d shareroom; then
            ready=1
            break
        fi
        sleep 1
    done
    if [[ $ready != 1 ]]; then
        echo 'Isolated PostgreSQL server did not become ready' >&2
        return 1
    fi
    "$query" <<'SQL'
CREATE SCHEMA shareroom_pilot AUTHORIZATION postgres;
REVOKE ALL ON SCHEMA shareroom_pilot FROM PUBLIC;
CREATE ROLE shareroom_migration LOGIN;
GRANT USAGE, CREATE ON SCHEMA shareroom_pilot TO shareroom_migration;
GRANT CREATE ON DATABASE shareroom TO shareroom_migration;
ALTER DATABASE shareroom SET search_path = shareroom_pilot;
SQL
    _standby_migrations | "$query" -U shareroom_migration --single-transaction -f - >/dev/null
    if [[ "$query" == pgb ]]; then
        "$query" -c "GRANT pg_create_subscription TO shareroom_migration"
    fi
    "$query" <<'SQL'
DO $$
BEGIN
    IF current_schema() IS DISTINCT FROM 'shareroom_pilot'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR EXISTS (SELECT FROM pg_hba_file_rules
                  WHERE error IS NOT NULL OR (type LIKE 'host%' AND auth_method <> 'scram-sha-256'))
       OR (SELECT count(*) FROM pg_attribute WHERE attrelid='file_assets'::regclass
           AND attname IN ('preparation_id','goal_id') AND atttypid='uuid'::regtype AND NOT attisdropped) <> 2
       OR NOT EXISTS (SELECT FROM pg_trigger
                      WHERE tgrelid = 'friendships'::regclass AND tgname = 'notify_friendship' AND tgenabled = 'O')
       OR NOT EXISTS (SELECT FROM pg_class
                      WHERE oid = 'native_screen_grants'::regclass AND relpersistence = 'u') THEN
        RAISE EXCEPTION 'Unexpected isolated V49 schema or host authentication';
    END IF;
END $$;
SQL
}

_standby_net_id=$(docker network create --internal --driver bridge "$LAB_NET")
_standby_start "$PRIMARY" primary -c wal_level=logical -c max_replication_slots=5 -c max_wal_senders=5
_standby_start "$STANDBY" standby -c max_sync_workers_per_subscription=2
_standby_prepare "$PRIMARY" pga
_standby_prepare "$STANDBY" pgb

# subscriber.sql checks that the V39 seed is the only row and prepares the initial sync.
