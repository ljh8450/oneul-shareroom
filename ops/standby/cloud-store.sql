-- PG17. Run once in a caller-owned transaction on the standby. Activating
-- the writer and enabling its schedule are separate administrative steps.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL createrole_self_grant = '';
SET LOCAL sr.cloud_install = 'transaction';

DO $preflight$
DECLARE
    admin_id oid := session_user::regrole;
    app_id oid := 'shareroom_pilot'::regnamespace;
    snapshot_id oid := 'sr_snapshot_owner'::regrole;
    cipher_id oid := 'sr_cipher'::regnamespace;
    cipher_owner oid := 'sr_cipher_owner'::regrole;
    cipher_sync oid := 'sr_cipher_sync'::regrole;
BEGIN
    IF current_setting('sr.cloud_install',true) IS DISTINCT FROM 'transaction'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user <> session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=admin_id AND rolcanlogin
                      AND rolcreaterole AND NOT rolsuper)
       OR NOT has_database_privilege(current_database(),'CREATE')
       OR NOT pg_try_advisory_xact_lock(226,248)
       OR to_regnamespace('sr_cloud') IS NOT NULL OR to_regnamespace('sr_guard') IS NOT NULL
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
                  ('sr_cloud_owner','sr_cloud_writer','sr_archive','sr_stream',
                   'shareroom_runtime','shareroom_migration')
                  OR (current_database()='postgres' AND rolname='sr_stage_load'))
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                  WHERE datname=current_database()))
       OR EXISTS (SELECT FROM pg_publication WHERE puballtables)
       OR EXISTS (SELECT FROM pg_prepared_xacts WHERE database=current_database())
    THEN RAISE EXCEPTION 'unexpected cloud store target or existing roles'; END IF;

    -- Catalogs only. Neither prior owner is assumed and no stored data is read.
    IF NOT EXISTS (SELECT FROM pg_namespace WHERE oid=app_id AND nspowner=snapshot_id)
       OR EXISTS (SELECT FROM pg_stat_activity WHERE usesysid IN (snapshot_id,cipher_owner))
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

    IF NOT EXISTS (SELECT FROM pg_namespace WHERE oid=cipher_id AND nspowner=cipher_owner)
       OR NOT has_schema_privilege(cipher_sync,cipher_id,'USAGE')
       OR NOT EXISTS (SELECT FROM pg_class WHERE relnamespace=cipher_id AND relname='parts'
                      AND relowner=cipher_owner AND relkind='r' AND relpersistence='p'
                      AND NOT (relrowsecurity OR relhastriggers OR relhasrules))
       OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
                  WHERE n.oid=cipher_id AND a.grantee<>cipher_owner AND
                    (a.grantee<>cipher_sync OR a.is_grantable OR a.privilege_type<>'USAGE'))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=cipher_id AND a.grantee<>cipher_owner AND
                    (a.grantee<>cipher_sync OR a.is_grantable OR c.relname<>'parts'
                     OR a.privilege_type NOT IN ('SELECT','INSERT')))
       OR EXISTS (SELECT FROM pg_attribute col JOIN pg_class c ON c.oid=col.attrelid
                  CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE c.relnamespace=cipher_id AND a.grantee<>cipher_owner AND
                    (a.grantee<>cipher_sync OR a.is_grantable OR c.relname<>'parts'
                     OR a.privilege_type<>'UPDATE' OR col.attname<>'payload'))
    THEN RAISE EXCEPTION 'unexpected independent cipher store'; END IF;
END
$preflight$;

CREATE ROLE sr_cloud_owner NOLOGIN NOINHERIT CONNECTION LIMIT 0;
CREATE ROLE sr_cloud_writer NOLOGIN NOINHERIT CONNECTION LIMIT 1;
GRANT sr_cloud_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
CREATE SCHEMA sr_cloud AUTHORIZATION sr_cloud_owner;
SET LOCAL ROLE sr_cloud_owner;
REVOKE ALL ON SCHEMA sr_cloud FROM PUBLIC;
CREATE TABLE sr_cloud.parts (
    name text COLLATE "C" PRIMARY KEY CHECK (name ~ '^[a-z_][a-z0-9_]{0,62}$'),
    payload bytea NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 16777216)
);
CREATE TABLE sr_cloud.state (
    id int PRIMARY KEY CHECK (id=1),
    active boolean NOT NULL DEFAULT false,
    expires timestamptz NOT NULL DEFAULT now(),
    budget bigint NOT NULL DEFAULT 0,
    used bigint NOT NULL DEFAULT 0,
    last_nonce bigint NOT NULL DEFAULT 0,
    last_ok timestamptz,
    snapshot timestamptz,
    prior_age_ms bigint,
    root text,
    pin text,
    runs bigint NOT NULL DEFAULT 0,
    changed int,
    failures int NOT NULL DEFAULT 0,
    reason text
);
REVOKE ALL ON TABLE sr_cloud.parts, sr_cloud.state FROM PUBLIC;
INSERT INTO sr_cloud.state (id) VALUES (1);
GRANT USAGE ON SCHEMA sr_cloud TO sr_cloud_writer;
GRANT SELECT, INSERT, UPDATE (payload) ON TABLE sr_cloud.parts TO sr_cloud_writer;
GRANT SELECT, UPDATE (used,last_nonce,last_ok,snapshot,prior_age_ms,root,pin,runs,changed,failures,reason)
    ON TABLE sr_cloud.state TO sr_cloud_writer;
-- This installer also runs the schedule. Only state access is granted here.
-- A managed administrator can already read ciphertext via pg_read_all_data.
GRANT USAGE ON SCHEMA sr_cloud TO SESSION_USER;
GRANT SELECT ON TABLE sr_cloud.state TO SESSION_USER;

DO $acl$
DECLARE
    admin_id oid := session_user::regrole;
    owner_id oid := 'sr_cloud_owner'::regrole;
    writer_id oid := 'sr_cloud_writer'::regrole;
    ns oid := 'sr_cloud'::regnamespace;
    parts_id oid := 'sr_cloud.parts'::regclass;
    state_id oid := 'sr_cloud.state'::regclass;
    mutable name[] := ARRAY['used','last_nonce','last_ok','snapshot','prior_age_ms','root',
                            'pin','runs','changed','failures','reason']::name[];
BEGIN
    IF current_user <> 'sr_cloud_owner'
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR (SELECT count(*) FROM pg_class WHERE oid IN (parts_id,state_id)
           AND relnamespace=ns AND relkind='r' AND relpersistence='p'
           AND NOT (relrowsecurity OR relhastriggers OR relhasrules)) <> 2
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace=ns
                  AND (relowner<>owner_id OR (oid NOT IN (parts_id,state_id) AND relkind<>'i')))
       OR EXISTS (SELECT FROM pg_proc WHERE pronamespace=ns)
       OR EXISTS (SELECT FROM sr_cloud.parts)
       OR NOT EXISTS (SELECT FROM sr_cloud.state WHERE id=1 AND NOT active AND expires=now()
                      AND budget=0 AND used=0 AND last_nonce=0 AND runs=0 AND failures=0)
    THEN RAISE EXCEPTION 'unexpected initial cloud store'; END IF;

    IF EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
               WHERE n.oid=ns AND a.grantee<>owner_id AND
                 (a.grantee NOT IN (writer_id,admin_id) OR a.is_grantable OR a.privilege_type<>'USAGE'))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id AND
                    (a.is_grantable OR NOT
                     ((c.oid=parts_id AND a.grantee=writer_id AND a.privilege_type IN ('SELECT','INSERT'))
                       OR (c.oid=state_id AND a.grantee IN (writer_id,admin_id) AND a.privilege_type='SELECT'))))
       OR EXISTS (SELECT FROM pg_attribute col JOIN pg_class c ON c.oid=col.attrelid
                  CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id AND
                    (a.grantee<>writer_id OR a.is_grantable OR a.privilege_type<>'UPDATE' OR NOT
                     ((c.oid=parts_id AND col.attname='payload')
                       OR (c.oid=state_id AND col.attname=ANY(mutable)))))
       OR NOT has_schema_privilege(writer_id,ns,'USAGE')
       OR NOT has_table_privilege(writer_id,parts_id,'SELECT')
       OR NOT has_table_privilege(writer_id,parts_id,'INSERT')
       OR NOT has_column_privilege(writer_id,parts_id,'payload','UPDATE')
       OR has_column_privilege(writer_id,parts_id,'name','UPDATE')
       OR NOT has_table_privilege(writer_id,state_id,'SELECT')
       OR EXISTS (SELECT FROM pg_attribute col WHERE col.attrelid=state_id
                  AND col.attnum>0 AND NOT col.attisdropped
                  AND has_column_privilege(writer_id,state_id,col.attnum,'UPDATE')
                      IS DISTINCT FROM (col.attname=ANY(mutable)))
       OR NOT has_schema_privilege(admin_id,ns,'USAGE')
       OR NOT has_table_privilege(admin_id,state_id,'SELECT')
       OR (has_any_column_privilege(admin_id,parts_id,'SELECT')
           IS DISTINCT FROM pg_has_role(admin_id,'pg_read_all_data','USAGE'))
       OR has_any_column_privilege(admin_id,parts_id,'INSERT,UPDATE,REFERENCES')
       OR has_any_column_privilege(admin_id,state_id,'INSERT,UPDATE,REFERENCES')
    THEN RAISE EXCEPTION 'unexpected cloud writer privileges'; END IF;
END
$acl$;

RESET ROLE;
GRANT sr_cloud_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
DO $seal$
DECLARE
    admin_id oid := session_user::regrole;
    owner_id oid := 'sr_cloud_owner'::regrole;
    writer_id oid := 'sr_cloud_writer'::regrole;
    sync_id oid := 'sr_cipher_sync'::regrole;
    role_id oid;
BEGIN
    IF current_user <> session_user THEN RAISE EXCEPTION 'unexpected installer role'; END IF;
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
               AND grantor=admin_id AND NOT admin_option)
    THEN REVOKE sr_cloud_owner FROM CURRENT_USER GRANTED BY CURRENT_USER; END IF;
    -- PG17 leaves the creator ADMIN only. The older sync client can already
    -- be active, so inspect it without changing its login or its memberships.
    FOREACH role_id IN ARRAY ARRAY[owner_id,writer_id,sync_id,'sr_cipher_owner'::regrole::oid,
                                  'sr_snapshot_owner'::regrole::oid]
    LOOP
        IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=role_id
                       AND rolconnlimit=CASE WHEN role_id IN (writer_id,sync_id) THEN 1 ELSE 0 END
                       AND (role_id=sync_id OR NOT rolcanlogin)
                       AND NOT (rolsuper OR rolcreatedb OR rolcreaterole
                             OR rolreplication OR rolinherit OR rolbypassrls))
           OR EXISTS (SELECT FROM pg_auth_members WHERE member=role_id)
           OR (SELECT count(*) FROM pg_auth_members WHERE roleid=role_id) <> 1
           OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=role_id AND member=admin_id
                          AND admin_option AND NOT (set_option OR inherit_option))
           OR pg_has_role(admin_id,role_id,'SET') OR pg_has_role(admin_id,role_id,'USAGE')
           OR has_database_privilege(role_id,current_database(),'CREATE')
           OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg\_%' AND nspowner<>role_id
                      AND has_schema_privilege(role_id,oid,'CREATE'))
           OR (role_id IN (owner_id,writer_id) AND
               (has_schema_privilege(role_id,'shareroom_pilot','USAGE,CREATE')
                OR has_schema_privilege(role_id,'sr_cipher','USAGE,CREATE')))
           OR (role_id NOT IN (owner_id,writer_id)
               AND has_schema_privilege(role_id,'sr_cloud','USAGE,CREATE'))
        THEN RAISE EXCEPTION 'unexpected cloud role privileges or membership'; END IF;
    END LOOP;
END
$seal$;
