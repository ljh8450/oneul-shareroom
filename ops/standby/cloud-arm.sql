-- Operator only. Supply sr.cloud_seconds and sr.cloud_bytes with
-- set_config(..., true) in the same caller-owned transaction. Seconds=0
-- disables the gate without changing the lifetime byte budget or counters.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.cloud_arm = 'transaction';

DO $operator$
DECLARE
    admin_id oid := session_user::regrole;
    owner_id oid := 'sr_cloud_owner'::regrole;
    writer_id oid := 'sr_cloud_writer'::regrole;
    role_id oid;
    ns oid := 'sr_cloud'::regnamespace;
    state_id oid := 'sr_cloud.state'::regclass;
    duration text := current_setting('sr.cloud_seconds',true);
    ceiling_bytes text := current_setting('sr.cloud_bytes',true);
BEGIN
    IF current_setting('sr.cloud_arm',true) IS DISTINCT FROM 'transaction'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user <> session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=admin_id AND rolcanlogin
                      AND rolcreaterole AND NOT rolsuper)
       OR NOT pg_try_advisory_xact_lock(226,248)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid=state_id AND relnamespace=ns
                      AND relowner=owner_id AND relkind='r' AND relpersistence='p'
                      AND NOT (relrowsecurity OR relhastriggers OR relhasrules OR relhassubclass))
       OR NOT has_table_privilege(admin_id,state_id,'SELECT')
       OR has_any_column_privilege(admin_id,state_id,'INSERT,UPDATE,REFERENCES')
       OR (has_any_column_privilege(admin_id,'sr_cloud.parts','SELECT')
           IS DISTINCT FROM pg_has_role(admin_id,'pg_read_all_data','USAGE'))
       OR has_any_column_privilege(admin_id,'sr_cloud.parts','INSERT,UPDATE,REFERENCES')
       -- Effective privileges alone cannot distinguish a new grant from the
       -- platform's existing cluster-wide read. Verify the actual ACL as well.
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid='sr_cloud.parts'::regclass
                      AND relnamespace=ns AND relowner=owner_id AND relkind='r'
                      AND relpersistence='p' AND NOT (relrowsecurity OR relhastriggers
                          OR relhasrules OR relhassubclass))
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.oid='sr_cloud.parts'::regclass AND a.grantee<>owner_id AND
                    (a.is_grantable OR a.grantee<>writer_id OR a.privilege_type NOT IN ('SELECT','INSERT')))
       OR EXISTS (SELECT FROM pg_attribute col CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE col.attrelid='sr_cloud.parts'::regclass AND a.grantee<>owner_id AND
                    (a.is_grantable OR a.grantee<>writer_id OR a.privilege_type<>'UPDATE'
                     OR col.attname<>'payload'))
       OR has_schema_privilege(writer_id,ns,'CREATE')
       OR has_table_privilege(writer_id,state_id,'INSERT,DELETE,TRUNCATE,TRIGGER')
       OR EXISTS (SELECT FROM pg_attribute WHERE attrelid=state_id
                  AND attname IN ('id','active','expires','budget')
                  AND has_column_privilege(writer_id,state_id,attnum,'UPDATE'))
    THEN RAISE EXCEPTION 'unexpected cloud operator, state or privileges'; END IF;

    FOREACH role_id IN ARRAY ARRAY[owner_id,writer_id]
    LOOP
        IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=role_id
                       AND rolconnlimit=CASE WHEN role_id=writer_id THEN 1 ELSE 0 END
                       AND (role_id=writer_id OR NOT rolcanlogin)
                       AND NOT (rolsuper OR rolcreatedb OR rolcreaterole
                             OR rolreplication OR rolinherit OR rolbypassrls))
           OR EXISTS (SELECT FROM pg_auth_members WHERE member=role_id)
           OR (SELECT count(*) FROM pg_auth_members WHERE roleid=role_id) <> 1
           OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=role_id AND member=admin_id
                          AND admin_option AND NOT (set_option OR inherit_option))
           OR pg_has_role(admin_id,role_id,'SET') OR pg_has_role(admin_id,role_id,'USAGE')
        THEN RAISE EXCEPTION 'unexpected cloud owner or writer membership'; END IF;
    END LOOP;

    IF coalesce(duration,'') !~ '^(0|[1-9][0-9]{0,5})$'
    THEN RAISE EXCEPTION 'explicit cloud duration required'; END IF;
    IF duration <> '0' THEN
        IF duration::int NOT BETWEEN 60 AND 691200
           OR coalesce(ceiling_bytes,'') !~ '^[1-9][0-9]{4,8}$'
           OR ceiling_bytes::bigint NOT BETWEEN 16384 AND 268435456
        THEN RAISE EXCEPTION 'invalid cloud duration or lifetime budget'; END IF;
        IF EXISTS (SELECT FROM pg_roles WHERE rolname IN ('shareroom_runtime','sr_archive','sr_stream'))
           OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                      WHERE datname=current_database()))
           OR has_schema_privilege(writer_id,'shareroom_pilot','USAGE,CREATE')
           OR has_schema_privilege(writer_id,'sr_cipher','USAGE,CREATE')
        THEN RAISE EXCEPTION 'unexpected cloud activation target'; END IF;
    END IF;
END
$operator$;

GRANT sr_cloud_owner TO CURRENT_USER WITH SET TRUE, INHERIT FALSE;
SET LOCAL ROLE sr_cloud_owner;
DO $gate$
DECLARE
    seconds_requested int := current_setting('sr.cloud_seconds')::int;
    spent bigint;
    ceiling_bytes bigint;
BEGIN
    -- Serialize with the writer. Never replenish used or clear replay state.
    SELECT used INTO STRICT spent FROM ONLY sr_cloud.state WHERE id=1 FOR UPDATE;
    IF seconds_requested=0 THEN
        UPDATE ONLY sr_cloud.state SET active=false, expires=clock_timestamp() WHERE id=1;
    ELSE
        ceiling_bytes := current_setting('sr.cloud_bytes')::bigint;
        IF spent < 0 OR spent >= ceiling_bytes
        THEN RAISE EXCEPTION 'invalid or exhausted cloud budget'; END IF;
        UPDATE ONLY sr_cloud.state
        SET active=true, expires=clock_timestamp()+make_interval(secs=>seconds_requested),
            budget=ceiling_bytes
        WHERE id=1;
    END IF;
    IF NOT FOUND THEN RAISE EXCEPTION 'missing cloud state'; END IF;
END
$gate$;

RESET ROLE;
GRANT sr_cloud_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
DO $seal$
DECLARE
    admin_id oid := session_user::regrole;
    owner_id oid := 'sr_cloud_owner'::regrole;
BEGIN
    IF current_user <> session_user THEN RAISE EXCEPTION 'unexpected operator role'; END IF;
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
               AND grantor=admin_id AND NOT admin_option)
    THEN REVOKE sr_cloud_owner FROM CURRENT_USER GRANTED BY CURRENT_USER; END IF;
    IF EXISTS (SELECT FROM pg_auth_members WHERE member=owner_id)
       OR (SELECT count(*) FROM pg_auth_members WHERE roleid=owner_id) <> 1
       OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
                      AND admin_option AND NOT (set_option OR inherit_option))
       OR pg_has_role(admin_id,owner_id,'SET') OR pg_has_role(admin_id,owner_id,'USAGE')
    THEN RAISE EXCEPTION 'cloud owner not sealed after gate change'; END IF;
END
$seal$;
