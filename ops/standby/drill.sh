#!/usr/bin/env bash
# Local or public CI. New containers only. Never use saved credentials.
set +x
set -euo pipefail
cd "$(dirname "$0")/../.."
. ./ops/standby/bootstrap-test.sh
dir=ops/standby
pga < "$dir/fixtures.sql"
if [[ $# == 1 && $1 == --archive ]]; then
    . ./ops/standby/test-archive.sh
    exit
fi
for db in "$PRIMARY" "$STANDBY"; do
    docker cp "$dir/." "$db":/tmp/dr
done
sa() { pga -U shareroom_migration "$@"; }
sb() { pgb -U shareroom_migration "$@"; }
check() {
    [[ "$1" == "$2" ]] || { echo "STANDBY_FAILED $3" >&2; exit 1; }
}
expect_rejection() {
    local label=$1
    shift
    if "$@" >/dev/null 2>&1; then echo "STANDBY_FAILED $label" >&2; exit 1; fi
}
until_true() {
    for i in {1..100}; do
        if [[ $(pgb -c "$1") == t ]]; then return; fi
        sleep 0.4
    done
    echo "STANDBY_FAILED $2" >&2
    exit 1
}
tick() { sa -c 'SELECT sr_guard.beat()' >/dev/null; }
now_ms() { python3 -c 'import time;print(time.monotonic_ns()//1000000)'; }
a=$(sa < "$dir/preflight.sql")
b=$(sb < "$dir/preflight.sql")
python3 - "$a" "$b" <<'PY'
import sys,json
a,b=map(json.loads,sys.argv[1:])
assert a['schema_sha256']==b['schema_sha256'] and len(a['schema_sha256'])==64
for snapshot in (a,b):
    t=snapshot['relations']
    assert snapshot['postgres17'] and t['persistent']==116 and t['unlogged_excluded']==3
    assert t['without_pk']==0 and t['without_update_identity']==0 and t['identity_columns']==12
    assert t['persistent_sequences']==13 and t['cannot_set_owner']==0
assert a['replication']['logical_wal'] and a['replication']['max_slots']==5
assert b['access']['subscriber_create_prerequisites']
PY

# Check managed-service prerequisites before creating any subscription or slot.
sb -f /tmp/dr/connection-check.sql | python3 -c '
import json, sys
x = json.load(sys.stdin)
assert x["pg17"] and x["app_schema"] and x["core_log_safe"] and x["session_clear"]
assert x["clients"] == x["hidden"] == x["prepared"] == 0
assert x["log_statement"] == "none" and x["log_min_error_statement"] == "panic"
assert x["external_review_required"] is True
'
sb -d postgres -f /tmp/dr/connection-check.sql |
    python3 -c 'import json,sys; assert json.load(sys.stdin)["app_schema"] is False'
sb -f /tmp/dr/check-logs.sql
pgb -f /tmp/dr/check-logs.sql
expect_rejection 'ddl-logging' pgb -c "SET log_statement='ddl'" -f /tmp/dr/check-logs.sql
expect_rejection 'error-logging' pgb -c "SET log_min_error_statement='error'" -f /tmp/dr/check-logs.sql

# Keep a second role connected until the observation completes, independent of CI speed.
coproc MANAGED { pgb; }
managed_pid=$MANAGED_PID
managed_input=${MANAGED[1]}
printf "SET application_name='sr_fixture_managed';\n" >&"$managed_input"
until_true "SELECT EXISTS(SELECT FROM pg_stat_activity WHERE datname=current_database()
            AND application_name='sr_fixture_managed' AND state='idle')" managed-client
pgb -f /tmp/dr/connection-check.sql | python3 -c '
import json, sys
x = json.load(sys.stdin)
assert x["clients"] > 0 and x["session_clear"] is False
'
sb -f /tmp/dr/connection-check.sql | python3 -c '
import json, sys
x = json.load(sys.stdin)
assert x["hidden"] > 0 and x["session_clear"] is False
'
exec {managed_input}>&-
wait "$managed_pid"
sb -f /tmp/dr/connection-check.sql |
    python3 -c 'import json,sys; assert json.load(sys.stdin)["session_clear"] is True'
echo 'MANAGED_CHECK {"emptySchemaChecked":true,"unsafeLogCases":2,"hiddenClientRejected":true,"released":true}'

# Guard against reversed, nonempty and structurally incompatible targets.
expect_rejection 'wrong-side' sa -f /tmp/dr/subscriber.sql
pgb -c 'CREATE TABLE shareroom_pilot.test_extra(id int PRIMARY KEY)'
expect_rejection 'schema-change' sb -f /tmp/dr/subscriber.sql
pgb -c 'DROP TABLE shareroom_pilot.test_extra'
pgb -c "INSERT INTO data_export_revocations VALUES ('00000000-0000-4000-8000-000000000009',now())"
expect_rejection 'nonempty-subscriber' sb -f /tmp/dr/subscriber.sql
check "$(pgb -c 'SELECT count(*) FROM data_export_revocations')" 1 existing-preserved
check "$(pgb -c 'SELECT count(*) FROM service_measurement')" 1 seed-preserved
pgb -c "DELETE FROM data_export_revocations WHERE request_id='00000000-0000-4000-8000-000000000009'"
pgb -c 'CREATE ROLE shareroom_runtime LOGIN'
pgb -c 'GRANT USAGE ON SCHEMA shareroom_pilot TO shareroom_runtime; GRANT INSERT ON shareroom_pilot.personal_tasks TO shareroom_runtime'
expect_rejection 'runtime-not-fenced' sb -f /tmp/dr/subscriber.sql
pgb -c 'REVOKE INSERT ON shareroom_pilot.personal_tasks FROM shareroom_runtime; ALTER ROLE shareroom_runtime NOLOGIN'
sb -f /tmp/dr/subscriber.sql
pga -f /tmp/dr/admin-source.sql
sa -f /tmp/dr/publisher.sql
expect_rejection 'reinstall' sa -f /tmp/dr/publisher.sql
check "$(pga -c "SELECT count(*) FROM pg_publication_tables WHERE pubname='sr_v48_pub'")" 117 publication
check "$(pga -c "SELECT has_table_privilege('sr_stream','accounts','SELECT') AND NOT has_table_privilege('sr_stream','accounts','INSERT,UPDATE,DELETE') AND NOT has_table_privilege('sr_stream','meeting_media_peers','SELECT')")" t stream-role
printf "ALTER ROLE sr_stream PASSWORD '%s';\n" "$LAB_PASSWORD" | pga
# Plain transport applies only to this disposable internal network.
start_ms=$(now_ms)
printf "CREATE SUBSCRIPTION sr_v48_sub CONNECTION 'host=primary user=sr_stream password=%s dbname=shareroom sslmode=disable' PUBLICATION sr_v48_pub WITH (slot_name='sr_v48_slot',disable_on_error=true);\n" "$LAB_PASSWORD" | sb
until_true "SELECT count(*)=117 FROM pg_subscription_rel WHERE srsubstate='r'" initial-copy
initial_ms=$(( $(now_ms) - start_ms ))
check "$(pgb -c "SELECT title FROM personal_tasks")" standby-v1 initial-content
check "$(pgb -c 'SELECT count(*) FROM service_measurement')" 1 singleton
pulse_state() { sb -f /tmp/dr/status.sql | python3 -c 'import json,sys;print(json.load(sys.stdin)["state"])'; }
check "$(pulse_state)" current heartbeat
pga -f /tmp/dr/source-health.sql | python3 -c 'import sys,json;x=json.load(sys.stdin);assert x["active"] and not x["lost"] and x["slots"]==1 and x["publication_tables"]==117 and x["publication_exact"]'
# A heartbeat can advance even when deletes are excluded. Evaluate both sides.
sa -c "ALTER PUBLICATION sr_v48_pub SET (publish='insert, update')"
pga -f /tmp/dr/source-health.sql | python3 -c 'import sys,json;assert json.load(sys.stdin)["publication_exact"] is False'
sa -c "ALTER PUBLICATION sr_v48_pub SET (publish='insert, update, delete, truncate')"
# Test five stale thresholds by changing the publisher clock sample in the lab only.
for sample in "75 delayed" "130 warning" "190 alert" "250 critical" "310 overdue" "-90 unverified"; do
    read -r delta expected <<< "$sample"
    rev=$(pga -c "UPDATE sr_guard.pulse SET tick=tick+1,sampled_at=clock_timestamp()-($delta * interval '1 second') RETURNING tick")
    until_true "SELECT tick=$rev FROM sr_guard.pulse" late-marker
    check "$(pulse_state)" "$expected" "marker-$expected"
done
tick
until_true "SELECT tick=8 FROM sr_guard.pulse" fresh-marker
align() {
    sb "$@" -v original_fenced=on -v reviewed_recovery_point=on -v external_workers_stopped=on -f /tmp/dr/align-sequences.sql
}
expect_rejection 'alignment-running' align

pga <<'SQL'
BEGIN;
UPDATE personal_tasks SET title='must-not-arrive',version=2;
ROLLBACK;
BEGIN;
INSERT INTO data_requests(id,account_id,kind,status,requested_at,updated_at,expires_at)
SELECT '00000000-0000-4000-8000-000000000003',id,'EXPORT','READY',now(),now(),now()+interval '1 day' FROM accounts;
INSERT INTO data_request_events(request_id,state,occurred_at)
SELECT id,'PENDING',now() FROM data_requests;
INSERT INTO data_export_revocations SELECT id,now() FROM data_requests;
SELECT setval('team_notice_generation',101,true);
SELECT sr_guard.beat();
COMMIT;
SQL
until_true 'SELECT tick=9 FROM sr_guard.pulse' transaction
check "$(pgb -c "SELECT title='standby-v1' AND (SELECT count(*)=1 FROM data_request_events) AND (SELECT count(*)=1 FROM data_export_revocations) FROM personal_tasks")" t rollback
# Test one committed write during a simulated delivery outage, then resume.
sb -c 'ALTER SUBSCRIPTION sr_v48_sub DISABLE'
until_true "SELECT NOT EXISTS(SELECT FROM pg_stat_subscription WHERE subname='sr_v48_sub' AND pid IS NOT NULL)" pause
check "$(pulse_state)" unverified disabled
pga <<'SQL'
BEGIN;
UPDATE personal_tasks SET title='standby-v2',version=2;
INSERT INTO data_request_events(request_id,state,occurred_at) SELECT id,'READY',now() FROM data_requests;
INSERT INTO personal_tasks(id,owner_id,title)
SELECT '00000000-0000-4000-8000-000000000004',id,'remove' FROM accounts;
SELECT sr_guard.beat();
COMMIT;
SQL
check "$(pgb -c 'SELECT title FROM personal_tasks')" standby-v1 paused
resume_ms=$(now_ms)
sb -c 'ALTER SUBSCRIPTION sr_v48_sub ENABLE'
until_true 'SELECT tick=10 FROM sr_guard.pulse' resumed
catchup_ms=$(( $(now_ms) - resume_ms ))
check "$(pgb -c "SELECT count(*)=2 AND (SELECT count(*)=2 FROM data_request_events) FROM personal_tasks")" t catchup
# A sequence allocation beyond the latest pulse must be covered by the table maximum.
pga <<'SQL'
BEGIN;
DELETE FROM personal_tasks WHERE title='remove';
SELECT sr_guard.beat();
INSERT INTO data_request_events(request_id,state,occurred_at) SELECT id,'REVOKED',now() FROM data_requests;
COMMIT;
SQL
until_true 'SELECT tick=11 FROM sr_guard.pulse' before-fence
check "$(pgb -c "SELECT count(*)=1 AND min(title)='standby-v2' FROM personal_tasks")" t delete
check "$(pulse_state)" current pre-stop
# Stopping the publisher is allowed only in this internal synthetic lab.
docker stop -t 5 "$PRIMARY" >/dev/null
check "$(docker inspect -f '{{.State.Running}}' "$PRIMARY")" false fence
fenced_ms=$(now_ms)
age_ms=$(pgb -c "SELECT ceil(extract(epoch FROM clock_timestamp()-sampled_at)*1000)::bigint FROM sr_guard.pulse")
sb -c 'ALTER SUBSCRIPTION sr_v48_sub DISABLE'
until_true "SELECT NOT EXISTS(SELECT FROM pg_stat_subscription WHERE subname='sr_v48_sub' AND pid IS NOT NULL)" fence
sb -f /tmp/dr/status.sql
expect_rejection 'missing-attestation' sb -f /tmp/dr/align-sequences.sql
# The lab knows exactly when it stopped A. Never automate this attestation in production.
errors=$(pgb -c "SELECT apply_error_count FROM pg_stat_subscription_stats WHERE subname='sr_v48_sub' AND sync_error_count=0")
[[ "$errors" == 0 || "$errors" == 1 ]]
expect_rejection 'unexpected-error-counter' align -v reviewed_apply_errors=2
if [[ "$errors" == 1 ]]; then expect_rejection 'unreviewed-outage' align; fi
check "$(pgb -c "SELECT count(*)=3 AND max(id)=3 AND (SELECT count(*)=1 FROM data_export_revocations) FROM data_request_events")" t reviewed
align -v reviewed_apply_errors="$errors" >/dev/null
check "$(pgb -c "SELECT nextval('team_notice_generation')")" 102 custom-sequence
check "$(pgb -c "INSERT INTO data_request_events(request_id,state,occurred_at) SELECT id,'REVOKED',now() FROM data_requests RETURNING id")" 4 identity
check "$(pgb -c "SELECT count(*) FROM data_request_events")" 4 readback
elapsed_ms=$(( $(now_ms) - fenced_ms ))
[[ "$age_ms" =~ ^[0-9]+$ && "$age_ms" -le 300000 && $elapsed_ms -le 1800000 ]]
printf 'STANDBY_DRILL {"relations":116,"ready":117,"unloggedExcluded":3,"aligned":13,"reviewedApplyErrors":%s,"initialMs":%s,"resumeMs":%s,"fencedToSqlReadMs":%s,"sampleAgeAfterStopMs":%s,"rollback":true,"delete":true,"lagCases":6,"misconfiguredSourceRejected":true,"occupiedTargetRejected":true,"writableTargetRejected":true,"rejoined":true,"productionAcceptance":"unassessed"}\n' "$errors" "$initial_ms" "$catchup_ms" "$elapsed_ms" "$age_ms"
