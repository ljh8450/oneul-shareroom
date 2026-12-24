-- PG17, once on the sealed standby. The caller owns the outer transaction.
-- Keep both roles NOLOGIN. Authenticating the sync client is a separate step.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL createrole_self_grant = '';
SET LOCAL sr.cipher_install = 'transaction';

DO $preflight$
DECLARE
    admin_id oid := session_user::regrole;
    snapshot_id oid := 'sr_snapshot_owner'::regrole;
    app_id oid := 'shareroom_pilot'::regnamespace;
BEGIN
    IF current_setting('sr.cipher_install',true) IS DISTINCT FROM 'transaction'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR session_user <> current_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=admin_id AND rolcanlogin
                      AND rolcreaterole AND NOT rolsuper)
       OR NOT has_database_privilege(current_database(),'CREATE')
       OR NOT pg_try_advisory_xact_lock(226,248)
       OR to_regnamespace('sr_cipher') IS NOT NULL OR to_regnamespace('sr_guard') IS NOT NULL
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
                  ('sr_cipher_owner','sr_cipher_sync','shareroom_runtime','shareroom_migration',
                   'sr_archive','sr_stream') OR (current_database()='postgres' AND rolname='sr_stage_load'))
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                  WHERE datname=current_database()))
       OR EXISTS (SELECT FROM pg_publication WHERE puballtables)
       OR EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
    THEN RAISE EXCEPTION 'unexpected cipher store target or existing roles'; END IF;

    -- Inspect catalogs only. Never assume the app owner role or read app rows.
    IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=snapshot_id AND rolconnlimit=0
                   AND NOT (rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole
                         OR rolreplication OR rolinherit OR rolbypassrls))
       OR EXISTS (SELECT FROM pg_stat_activity WHERE usesysid=snapshot_id)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=app_id AND nspowner=snapshot_id)
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=app_id AND relkind='r') <> 120
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=app_id AND relkind='r' AND relpersistence='p') <> 117
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=app_id AND relkind='S') <> 14
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=app_id AND relkind='S' AND relpersistence='p') <> 13
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace=app_id AND relowner<>snapshot_id)
       OR EXISTS (SELECT FROM pg_namespace n
                  CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
                  WHERE n.oid=app_id AND a.grantee<>snapshot_id)
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=app_id AND a.grantee<>snapshot_id)
       OR EXISTS (SELECT FROM pg_attribute col JOIN pg_class c ON c.oid=col.attrelid
                  CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE c.relnamespace=app_id AND a.grantee<>snapshot_id)
       OR EXISTS (SELECT FROM pg_proc p
                  LEFT JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a ON true
                  WHERE p.pronamespace=app_id AND (p.proowner<>snapshot_id OR a.grantee<>snapshot_id))
    THEN RAISE EXCEPTION 'expected a sealed application snapshot'; END IF;
END
$preflight$;

CREATE ROLE sr_cipher_owner NOLOGIN NOINHERIT CONNECTION LIMIT 0;
CREATE ROLE sr_cipher_sync NOLOGIN NOINHERIT CONNECTION LIMIT 1;
GRANT sr_cipher_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
CREATE SCHEMA sr_cipher AUTHORIZATION sr_cipher_owner;
SET LOCAL ROLE sr_cipher_owner;
REVOKE ALL ON SCHEMA sr_cipher FROM PUBLIC;
CREATE TABLE sr_cipher.parts (
    name text COLLATE "C" PRIMARY KEY CHECK (name ~ '^[a-z_][a-z0-9_]{0,62}$'),
    payload bytea NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 16777216)
);
REVOKE ALL ON TABLE sr_cipher.parts FROM PUBLIC;
GRANT USAGE ON SCHEMA sr_cipher TO sr_cipher_sync;
GRANT SELECT, INSERT, UPDATE (payload) ON TABLE sr_cipher.parts TO sr_cipher_sync;

DO $acl$
DECLARE
    owner_id oid := 'sr_cipher_owner'::regrole;
    sync_id oid := 'sr_cipher_sync'::regrole;
    ns oid := 'sr_cipher'::regnamespace;
    parts_id oid := 'sr_cipher.parts'::regclass;
BEGIN
    IF current_user <> 'sr_cipher_owner'
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid=parts_id AND relowner=owner_id
                      AND relkind='r' AND relpersistence='p' AND NOT relrowsecurity)
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace=ns
                  AND (relowner<>owner_id OR (oid<>parts_id AND relkind<>'i')))
       OR EXISTS (SELECT FROM pg_trigger WHERE tgrelid=parts_id)
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace=ns)
       OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
                  WHERE n.oid=ns AND a.grantee<>owner_id AND
                    (a.grantee<>sync_id OR a.is_grantable OR a.privilege_type<>'USAGE'))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id AND
                    (a.grantee<>sync_id OR a.is_grantable OR a.privilege_type NOT IN ('SELECT','INSERT')))
       OR EXISTS (SELECT FROM pg_attribute col CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE col.attrelid=parts_id AND a.grantee<>owner_id AND
                    (a.grantee<>sync_id OR a.is_grantable OR a.privilege_type<>'UPDATE' OR col.attname<>'payload'))
       OR NOT has_schema_privilege(sync_id,ns,'USAGE')
       OR NOT has_table_privilege(sync_id,parts_id,'SELECT')
       OR NOT has_table_privilege(sync_id,parts_id,'INSERT')
       OR NOT has_column_privilege(sync_id,parts_id,'payload','UPDATE')
       OR has_column_privilege(sync_id,parts_id,'name','UPDATE')
    THEN RAISE EXCEPTION 'unexpected cipher store privileges'; END IF;
END
$acl$;

RESET ROLE;
GRANT sr_cipher_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
DO $seal$
DECLARE
    admin_id oid := session_user::regrole;
    owner_id oid := 'sr_cipher_owner'::regrole;
    sync_id oid := 'sr_cipher_sync'::regrole;
    role_id oid;
BEGIN
    IF current_user <> session_user THEN RAISE EXCEPTION 'unexpected installer role'; END IF;
    -- Remove only the creator's temporary grant. PG17 retains ADMIN alone.
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
               AND grantor=admin_id AND NOT admin_option)
    THEN REVOKE sr_cipher_owner FROM CURRENT_USER GRANTED BY CURRENT_USER; END IF;
    FOREACH role_id IN ARRAY ARRAY[owner_id,sync_id,'sr_snapshot_owner'::regrole::oid]
    LOOP
        IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=role_id
                       AND rolconnlimit=CASE WHEN role_id=sync_id THEN 1 ELSE 0 END
                       AND NOT (rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole
                             OR rolreplication OR rolinherit OR rolbypassrls))
           OR EXISTS (SELECT FROM pg_auth_members WHERE member=role_id)
           OR (SELECT count(*) FROM pg_auth_members WHERE roleid=role_id) <> 1
           OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=role_id AND member=admin_id
                          AND admin_option AND NOT (set_option OR inherit_option))
           OR pg_has_role(admin_id,role_id,'SET') OR pg_has_role(admin_id,role_id,'USAGE')
           OR has_database_privilege(role_id,current_database(),'CREATE')
           OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg\_%' AND nspowner<>role_id
                      AND has_schema_privilege(role_id,oid,'CREATE'))
           OR (role_id IN (owner_id,sync_id) AND
               has_schema_privilege(role_id,'shareroom_pilot','USAGE,CREATE'))
        THEN RAISE EXCEPTION 'unexpected owner or sync role membership'; END IF;
    END LOOP;
END
$seal$;
