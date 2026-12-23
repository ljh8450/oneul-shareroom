-- Single psql session, reviewed V48 snapshot only. An early EOF must roll
-- back the role and schema as well as the data. No --single-transaction.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '20s';
SELECT set_config('sr.expected_db', :'sr_target_db', true) AS expected_db \gset
DO $preflight$
BEGIN
    IF current_database() <> current_setting('sr.expected_db')
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR session_user <> current_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user
                      AND rolcanlogin AND rolcreaterole AND NOT rolsuper)
       OR NOT has_database_privilege(current_database(), 'CREATE')
       OR NOT pg_try_advisory_xact_lock(226, 248)
       OR to_regnamespace('shareroom_pilot') IS NOT NULL
       OR to_regnamespace('sr_guard') IS NOT NULL
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
                    ('sr_snapshot_owner','shareroom_runtime','shareroom_migration','sr_archive','sr_stream')
                  OR (current_database()='postgres' AND rolname='sr_stage_load'))
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=
                    (SELECT oid FROM pg_database WHERE datname=current_database()))
       OR EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
    THEN RAISE EXCEPTION 'unexpected offline database, administrator or existing application'; END IF;
END
$preflight$;

-- PostgreSQL 17 grants a non-superuser creator ADMIN on the new role.
-- Keep that grant separate from the temporary SET grant made by the creator.
SET LOCAL createrole_self_grant = '';
CREATE ROLE sr_snapshot_owner NOLOGIN NOINHERIT CONNECTION LIMIT 0;
GRANT sr_snapshot_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
CREATE SCHEMA shareroom_pilot AUTHORIZATION sr_snapshot_owner;
SET LOCAL ROLE sr_snapshot_owner;
REVOKE ALL ON SCHEMA shareroom_pilot FROM PUBLIC;
DO $owner$
DECLARE
    owner_id oid := 'sr_snapshot_owner'::regrole;
    admin_id oid := session_user::regrole;
    ns oid := 'shareroom_pilot'::regnamespace;
BEGIN
    IF current_user <> 'sr_snapshot_owner'
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=owner_id AND rolconnlimit=0
          AND NOT (rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole
                   OR rolreplication OR rolinherit OR rolbypassrls))
       OR has_database_privilege(current_database(),'CREATE')
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=owner_id
                   OR (roleid=owner_id AND (member<>admin_id OR inherit_option)))
       OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id
                      AND member=admin_id AND admin_option)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR EXISTS (SELECT FROM pg_namespace n
                  CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
                  WHERE n.oid=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_namespace WHERE oid<>ns AND nspname NOT LIKE 'pg\_%'
                  AND has_schema_privilege(oid,'CREATE'))
       OR EXISTS (SELECT FROM pg_depend WHERE refclassid='pg_namespace'::regclass AND refobjid=ns)
    THEN RAISE EXCEPTION 'unexpected owner privileges or nonempty schema'; END IF;
END
$owner$;
\echo STAGE_READY
