-- Feed only after both producers succeed and the in-transaction content
-- checks pass. Check ACLs as the non-login owner before resetting the role.
\set ON_ERROR_STOP on
SET LOCAL search_path = pg_catalog;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot FROM PUBLIC;
DO $snapshot$
DECLARE
    owner_id oid := 'sr_snapshot_owner'::regrole;
    ns oid := 'shareroom_pilot'::regnamespace;
BEGIN
    IF current_user <> 'sr_snapshot_owner'
       OR current_database() <> current_setting('sr.expected_db')
       OR NOT ((current_database()='postgres' AND session_user='postgres')
            OR (current_database()='offline_trial' AND session_user='sr_trial_admin'))
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE oid=ns AND nspowner=owner_id)
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='r'
           AND relpersistence='p') <> 117
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='r'
           AND relpersistence='u') <> 3
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='S'
           AND relpersistence='p') <> 13
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='S'
           AND relpersistence='u') <> 1
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace=ns AND relowner<>owner_id)
       OR EXISTS (SELECT FROM pg_index i JOIN pg_class t ON t.oid=i.indrelid
                  WHERE t.relnamespace=ns AND NOT (i.indisvalid AND i.indisready))
       OR EXISTS (SELECT FROM pg_constraint WHERE connamespace=ns AND NOT convalidated)
       OR NOT EXISTS (SELECT FROM pg_trigger WHERE tgrelid='shareroom_pilot.friendships'::regclass
                      AND tgname='notify_friendship' AND tgenabled='O')
       OR NOT EXISTS (
           SELECT FROM shareroom_pilot.flyway_schema_history
           HAVING bool_and(success) AND count(*) FILTER (WHERE version IN ('48','49')) > 0
              AND max(version::int) = (SELECT CASE count(*) WHEN 0 THEN 48 WHEN 2 THEN 49 END
                  FROM pg_attribute WHERE attrelid='shareroom_pilot.file_assets'::regclass AND NOT attisdropped
                    AND attname IN ('preparation_id','goal_id') AND atttypid='uuid'::regtype)
       )
       OR EXISTS (SELECT FROM shareroom_pilot.flyway_schema_history WHERE NOT success)
       OR (SELECT count(*) FROM pg_proc WHERE pronamespace=ns AND prosecdef) <> 1
       OR NOT EXISTS (SELECT FROM pg_proc
          WHERE oid='shareroom_pilot.sync_pilot_web_incident(uuid,timestamptz,timestamptz,bigint,boolean)'::regprocedure
          AND proowner=owner_id AND prosecdef AND prokind='f' AND prorettype='uuid'::regtype
          AND proconfig=ARRAY['search_path=pg_catalog, shareroom_pilot, pg_temp'])
    THEN RAISE EXCEPTION 'unexpected offline owner or incomplete V48/V49 snapshot'; END IF;
    IF EXISTS (SELECT FROM pg_namespace n
               CROSS JOIN LATERAL aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
               WHERE n.oid=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_attribute col JOIN pg_class c ON c.oid=col.attrelid
                  CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_proc p
          LEFT JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a ON true
          WHERE p.pronamespace=ns AND (p.proowner<>owner_id OR a.grantee<>owner_id))
    THEN RAISE EXCEPTION 'unexpected offline object access'; END IF;
END
$snapshot$;

RESET ROLE;
GRANT sr_snapshot_owner TO CURRENT_USER WITH SET FALSE, INHERIT FALSE;
-- The creator's separate grant must not remain as a second membership.
-- The bootstrap superuser's automatic ADMIN-only grant is retained.
DO $seal$
DECLARE
    owner_id oid := 'sr_snapshot_owner'::regrole;
    admin_id oid := session_user::regrole;
BEGIN
    IF current_user <> session_user THEN RAISE EXCEPTION 'unexpected role after reset'; END IF;
    IF EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
               AND grantor=admin_id AND NOT admin_option)
    THEN
        REVOKE sr_snapshot_owner FROM CURRENT_USER GRANTED BY CURRENT_USER;
    END IF;
    IF NOT EXISTS (SELECT FROM pg_roles WHERE oid=owner_id AND rolconnlimit=0
          AND NOT (rolcanlogin OR rolsuper OR rolcreatedb OR rolcreaterole
                   OR rolreplication OR rolinherit OR rolbypassrls))
       OR has_database_privilege(owner_id,current_database(),'CREATE')
       OR EXISTS (SELECT FROM pg_namespace WHERE oid<>'shareroom_pilot'::regnamespace
                  AND nspname NOT LIKE 'pg\_%' AND has_schema_privilege(owner_id,oid,'CREATE'))
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=owner_id)
       OR (SELECT count(*) FROM pg_auth_members WHERE roleid=owner_id) <> 1
       OR NOT EXISTS (SELECT FROM pg_auth_members WHERE roleid=owner_id AND member=admin_id
                      AND admin_option AND NOT (set_option OR inherit_option))
       OR pg_has_role(admin_id,owner_id,'SET')
       OR pg_has_role(admin_id,owner_id,'USAGE')
    THEN RAISE EXCEPTION 'offline owner not sealed'; END IF;
END
$seal$;

\set sr_commit false
\if :{?sr_apply}
SELECT (:'sr_apply'='1') AS sr_commit \gset
\endif
\if :sr_commit
COMMIT;
\echo STAGE_COMMITTED
\else
ROLLBACK;
\echo STAGE_ROLLED_BACK
\endif
