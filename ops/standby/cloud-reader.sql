-- Phase 1 on A. Caller provides a transaction as the non-superuser administrator.
-- Only the schema grant belongs here. The migration owner grants object reads
-- separately in cloud-reader-grant.sql. Login and credentials are not set here.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '20s';
SET LOCAL createrole_self_grant = '';
SET LOCAL sr.cloud_install = 'reader';

DO $reader$
DECLARE
    ns oid := 'shareroom_pilot'::regnamespace;
    expected integer := coalesce(current_setting('sr.cloud_schema',true)::integer,48);
    admin_id oid := current_user::regrole;
    migration_id oid := 'shareroom_migration'::regrole;
    archive_id oid := 'sr_archive'::regrole;
    reader_id oid;
    inventory text;
BEGIN
    IF current_setting('sr.cloud_install',true) IS DISTINCT FROM 'reader'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR session_user <> current_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='cloud_a' AND current_user IN ('postgres','sr_trial_admin')))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=admin_id AND rolcanlogin
                      AND rolcreaterole AND NOT rolsuper)
       OR NOT has_schema_privilege(ns,'USAGE WITH GRANT OPTION')
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
                  ('sr_snapshot_owner','sr_cipher_owner','sr_cipher_sync','sr_cloud_read'))
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                  WHERE datname=current_database()))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=archive_id AND NOT
                  (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication))
    THEN RAISE EXCEPTION 'unexpected source, administrator or existing reader'; END IF;

    -- Same pinned definitions as backup-reader.sql, including four unlogged
    -- objects for drift detection only. The administrator needs no access to rows.
    SELECT encode(sha256(convert_to(string_agg(
               relname::text || ':' || relkind::text || ':' || relpersistence::text,
               E'\n' ORDER BY relname::text COLLATE "C"), 'UTF8')), 'hex')
      INTO inventory FROM pg_class WHERE relnamespace=ns AND relkind IN ('r','S','p','f');
    IF expected NOT IN (48,49,50,51,52)
       OR inventory IS DISTINCT FROM (CASE WHEN expected=52
               THEN 'b146045aed52529c0ee404da45c0a8a58d4e5321efed2e42a9a19fc19539f9d7'
               WHEN expected=51
               THEN '5297a42aad8d96e621418f0986d30229a30ddd13b350b878876957523e733cd8'
               WHEN expected=50
               THEN '659ad113ff5b54ba2a51568aec9c2f660cebe306eb714f4f303e87b02782434d'
               ELSE '7d71b05c5fad5745489bc1197b4e3f3d1f45192f8a1605c3ab4e906f2b062800' END)
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace=ns AND relkind IN ('r','S')
                  AND (relowner<>migration_id OR relrowsecurity))
    THEN RAISE EXCEPTION 'unexpected inventory or owner'; END IF;

    CREATE ROLE sr_cloud_read NOLOGIN NOINHERIT NOSUPERUSER NOCREATEDB NOCREATEROLE
        NOREPLICATION NOBYPASSRLS CONNECTION LIMIT 1;
    ALTER ROLE sr_cloud_read SET default_transaction_read_only = on;
    ALTER ROLE sr_cloud_read SET search_path = pg_catalog;
    COMMENT ON ROLE sr_cloud_read IS 'Dedicated cloud snapshot reader. Persistent tables and sequences only.';
    GRANT USAGE ON SCHEMA shareroom_pilot TO sr_cloud_read;
    reader_id := 'sr_cloud_read'::regrole;

    -- PG17 gives the creator ADMIN only. It must not gain SET or INHERIT.
    IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=reader_id AND rolconnlimit=1
                   AND NOT (rolcanlogin OR rolsuper OR rolbypassrls OR rolcreaterole
                            OR rolcreatedb OR rolreplication OR rolinherit))
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=reader_id)
       OR (SELECT count(*) FROM pg_auth_members WHERE roleid=reader_id) <> 1
       OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=reader_id AND member=admin_id
                      AND admin_option AND NOT (set_option OR inherit_option))
       OR NOT has_schema_privilege(reader_id,ns,'USAGE')
       OR has_schema_privilege(reader_id,ns,'USAGE WITH GRANT OPTION')
       OR has_database_privilege(reader_id,current_database(),'CREATE')
       OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg\_%'
                  AND has_schema_privilege(reader_id,oid,'CREATE'))
       OR EXISTS (SELECT FROM pg_proc p WHERE p.pronamespace=ns AND
                  has_function_privilege(reader_id,p.oid,'EXECUTE') AND
                  (p.prosecdef OR NOT has_function_privilege(archive_id,p.oid,'EXECUTE')))
    THEN RAISE EXCEPTION 'unexpected reader privileges'; END IF;
END
$reader$;
