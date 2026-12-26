-- Feed only when age AND pg_restore have both exited successfully.
\set ON_ERROR_STOP on
SET LOCAL search_path = pg_catalog;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
REVOKE EXECUTE ON ALL FUNCTIONS IN SCHEMA shareroom_pilot FROM PUBLIC;
DO $check$
DECLARE
    owner_id oid := current_user::regrole;
    ns oid := 'shareroom_pilot'::regnamespace;
BEGIN
    IF current_database() <> current_setting('sr.expected_db')
       OR current_user <> 'sr_stage_load' OR session_user <> current_user
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='r'
           AND relpersistence='p') <> 117
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='r'
           AND relpersistence='u') <> 3
       OR (SELECT count(*) FROM pg_class WHERE relnamespace=ns AND relkind='S') <> 14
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
    THEN RAISE EXCEPTION 'incomplete staged V48/V49 snapshot'; END IF;
    IF EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
               WHERE n.oid=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_attribute col JOIN pg_class c ON c.oid=col.attrelid
                  CROSS JOIN LATERAL aclexplode(col.attacl) a
                  WHERE c.relnamespace=ns AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_proc p
          LEFT JOIN LATERAL aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a ON true
          WHERE p.pronamespace=ns AND (p.proowner<>owner_id OR a.grantee<>owner_id))
    THEN RAISE EXCEPTION 'unexpected grants in staging schema'; END IF;
END
$check$;
\if :{?sr_rehearse}
ROLLBACK;
\echo STAGE_ROLLED_BACK
\else
COMMIT;
\echo STAGE_COMMITTED
\endif
