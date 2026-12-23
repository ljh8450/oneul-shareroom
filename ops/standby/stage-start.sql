-- First input in ONE psql session, without --single-transaction. An early EOF
-- must disconnect with the transaction still open, never implicitly commit it.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '20s';
SELECT set_config('sr.expected_db', :'sr_target_db', true) AS expected_db \gset
DO $check$
DECLARE
    owner_id oid := current_user::regrole;
    ns oid := 'shareroom_pilot'::regnamespace;
BEGIN
    IF current_database() <> current_setting('sr.expected_db')
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user <> 'sr_stage_load' OR session_user <> current_user
       OR NOT pg_try_advisory_xact_lock(226, 248)
       OR has_database_privilege(current_database(), 'CREATE')
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=owner_id AND rolcanlogin
          AND rolconnlimit=1 AND NOT (rolsuper OR rolcreatedb OR rolcreaterole
          OR rolreplication OR rolinherit OR rolbypassrls))
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=owner_id OR roleid=owner_id)
       OR EXISTS (SELECT FROM pg_roles WHERE rolname='shareroom_runtime')
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=
                    (SELECT oid FROM pg_database WHERE datname=current_database()))
       OR EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
       OR EXISTS (SELECT FROM pg_stat_activity WHERE datname=current_database()
                    AND pid<>pg_backend_pid() AND usename=current_user)
    THEN RAISE EXCEPTION 'unexpected staging database, role or active writer'; END IF;
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR EXISTS (SELECT FROM pg_namespace n
             CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl,acldefault('n', n.nspowner))) a
             WHERE n.oid=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg\_%'
                    AND oid<>ns AND has_schema_privilege(oid,'CREATE'))
       OR EXISTS (SELECT FROM pg_depend WHERE refclassid='pg_namespace'::regclass AND refobjid=ns)
       OR to_regnamespace('sr_guard') IS NOT NULL
    THEN RAISE EXCEPTION 'expected a private empty application schema'; END IF;
END
$check$;
\echo STAGE_READY
