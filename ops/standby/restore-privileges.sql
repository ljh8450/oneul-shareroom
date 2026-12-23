-- psql only. Use after an offline V48 restore with --no-owner --no-privileges.
-- No connects, role switches, runtime grants or changes to the source database.
\set ON_ERROR_STOP on
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout = '2s';
SET LOCAL statement_timeout = '10s';

DO $guard$
DECLARE
    ns oid;
    target oid;
BEGIN
    IF current_database() <> 'archive_restore'
        OR current_setting('server_version_num')::integer / 10000 <> 17
        OR current_user <> 'restore_owner'
        OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname=current_user
            AND NOT (rolcanlogin OR rolsuper OR rolbypassrls OR rolreplication
                     OR rolcreatedb OR rolcreaterole))
        OR EXISTS (SELECT FROM pg_auth_members
                   WHERE member=current_user::regrole OR roleid=current_user::regrole)
    THEN
        RAISE EXCEPTION 'expected a dedicated offline restore owner and database';
    END IF;
    ns := 'shareroom_pilot'::regnamespace;
    target := 'shareroom_pilot.sync_pilot_web_incident(uuid,timestamptz,timestamptz,bigint,boolean)'::regprocedure;
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=current_user::regrole)
        OR (SELECT count(*) <> 120 OR bool_or(relowner<>current_user::regrole)
              FROM pg_class WHERE relnamespace=ns AND relkind='r')
        OR (SELECT count(*) FROM pg_proc WHERE pronamespace=ns AND prosecdef) <> 1
        OR NOT EXISTS (SELECT FROM pg_proc WHERE oid=target AND prosecdef
              AND prokind='f' AND proowner=current_user::regrole AND prorettype='uuid'::regtype
              AND proconfig=ARRAY['search_path=pg_catalog, shareroom_pilot, pg_temp'])
    THEN
        RAISE EXCEPTION 'unexpected restored objects or function settings';
    END IF;
END
$guard$;

REVOKE ALL ON FUNCTION shareroom_pilot.sync_pilot_web_incident(
    uuid,timestamptz,timestamptz,bigint,boolean) FROM PUBLIC;

DO $check$
BEGIN
    IF EXISTS (
        SELECT FROM pg_proc p
        CROSS JOIN LATERAL aclexplode(coalesce(p.proacl, acldefault('f', p.proowner))) a
        WHERE p.oid='shareroom_pilot.sync_pilot_web_incident(uuid,timestamptz,timestamptz,bigint,boolean)'::regprocedure
          AND a.privilege_type='EXECUTE' AND a.grantee<>p.proowner
    ) THEN
        RAISE EXCEPTION 'unexpected function grants: keep restore isolated';
    END IF;
END
$check$;
COMMIT;
