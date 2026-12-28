-- Phase 2 on A. Run in a separate transaction as the actual migration owner.
-- No password, role activation, schema changes or default grants in this step.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL lock_timeout = '3s';
SET LOCAL statement_timeout = '20s';
SET LOCAL sr.cloud_install = 'grants';

DO $grants$
DECLARE
    ns oid := 'shareroom_pilot'::regnamespace;
    expected integer := coalesce(current_setting('sr.cloud_schema',true)::integer,48);
    reader_id oid := 'sr_cloud_read'::regrole;
    archive_id oid := 'sr_archive'::regrole;
    inventory text;
    objects oid[];
    tables_sql text;
    sequences_sql text;
    table_count integer;
    sequence_count integer;
BEGIN
    IF current_setting('sr.cloud_install',true) IS DISTINCT FROM 'grants'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_database() NOT IN ('postgres','cloud_a')
       OR session_user <> current_user OR current_user <> 'shareroom_migration'
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN
                  ('sr_snapshot_owner','sr_cipher_owner','sr_cipher_sync'))
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database
                  WHERE datname=current_database()))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=archive_id AND NOT
                  (rolsuper OR rolbypassrls OR rolcreaterole OR rolcreatedb OR rolreplication))
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=reader_id AND rolconnlimit=1
                  AND NOT (rolcanlogin OR rolsuper OR rolbypassrls OR rolcreaterole
                           OR rolcreatedb OR rolreplication OR rolinherit)
                  AND rolconfig @> ARRAY['default_transaction_read_only=on','search_path=pg_catalog'])
       OR EXISTS (SELECT FROM pg_auth_members WHERE member=reader_id)
       OR (SELECT count(*) FROM pg_auth_members WHERE roleid=reader_id) <> 1
       OR NOT EXISTS (SELECT FROM pg_auth_members m JOIN pg_roles a ON a.oid=m.member
                     WHERE m.roleid=reader_id AND m.admin_option AND NOT (m.set_option OR m.inherit_option)
                       AND a.rolcreaterole AND NOT a.rolsuper AND a.rolcanlogin
                       AND (a.rolname='postgres' OR (current_database()='cloud_a' AND a.rolname='sr_trial_admin')))
       OR NOT has_schema_privilege(reader_id,ns,'USAGE')
       OR has_schema_privilege(reader_id,ns,'USAGE WITH GRANT OPTION')
       OR has_database_privilege(reader_id,current_database(),'CREATE')
       OR EXISTS (SELECT FROM pg_namespace WHERE nspname NOT LIKE 'pg\_%'
                  AND has_schema_privilege(reader_id,oid,'CREATE'))
       OR EXISTS (SELECT FROM pg_default_acl d CROSS JOIN LATERAL aclexplode(d.defaclacl) a
                  WHERE a.grantee=reader_id)
    THEN RAISE EXCEPTION 'unexpected source, migration owner or reader'; END IF;

    -- Existing PUBLIC invoker rights are not changed. Refuse SECURITY DEFINER
    -- access, direct EXECUTE grants and functions outside the archive baseline.
    IF EXISTS (SELECT FROM pg_proc p WHERE p.pronamespace=ns AND
              (p.proowner=reader_id
               OR EXISTS (SELECT FROM aclexplode(p.proacl) a WHERE a.grantee=reader_id)
               OR (has_function_privilege(reader_id,p.oid,'EXECUTE') AND
                   (p.prosecdef OR NOT has_function_privilege(archive_id,p.oid,'EXECUTE')))))
       OR expected NOT IN (48,49,50,51,52)
       OR (SELECT count(*) FROM pg_attribute
           WHERE attrelid='shareroom_pilot.file_assets'::regclass AND NOT attisdropped
             AND attname IN ('preparation_id','goal_id') AND atttypid='uuid'::regtype)
           <> (CASE WHEN expected IN (49,50,51,52) THEN 2 ELSE 0 END)
       OR (SELECT count(*) FROM pg_attribute
           WHERE attrelid IN (to_regclass('shareroom_pilot.study_timers'),to_regclass('shareroom_pilot.study_intervals'))
             AND attname='task_id' AND NOT attisdropped AND atttypid='uuid'::regtype)
           <> (CASE WHEN expected IN (51,52) THEN 2 ELSE 0 END)
       OR NOT (SELECT count(*) FILTER (WHERE version=expected::text AND success)=1
                  AND bool_and(success) AND max(version::integer)=expected
               FROM shareroom_pilot.flyway_schema_history)
    THEN RAISE EXCEPTION 'unexpected function access or migration history'; END IF;

    -- Pin all 134/137/141/142 definitions. Grant only the 130/133/137/138 persistent
    -- objects from the same catalog snapshot. Never grant reads of live media.
    SELECT encode(sha256(convert_to(string_agg(
               relname::text || ':' || relkind::text || ':' || relpersistence::text,
               E'\n' ORDER BY relname::text COLLATE "C"), 'UTF8')), 'hex'),
           array_agg(oid ORDER BY oid),
           count(*) FILTER (WHERE relkind='r' AND relpersistence='p'),
           count(*) FILTER (WHERE relkind='S' AND relpersistence='p'),
           string_agg(format('shareroom_pilot.%I',relname),', ' ORDER BY relname)
               FILTER (WHERE relkind='r' AND relpersistence='p'),
           string_agg(format('shareroom_pilot.%I',relname),', ' ORDER BY relname)
               FILTER (WHERE relkind='S' AND relpersistence='p')
      INTO inventory,objects,table_count,sequence_count,tables_sql,sequences_sql
      FROM pg_class WHERE relnamespace=ns AND relkind IN ('r','S','p','f');
    IF inventory IS DISTINCT FROM (CASE WHEN expected=52
               THEN 'b146045aed52529c0ee404da45c0a8a58d4e5321efed2e42a9a19fc19539f9d7'
               WHEN expected=51
               THEN '5297a42aad8d96e621418f0986d30229a30ddd13b350b878876957523e733cd8'
               WHEN expected=50
               THEN '659ad113ff5b54ba2a51568aec9c2f660cebe306eb714f4f303e87b02782434d'
               ELSE '7d71b05c5fad5745489bc1197b4e3f3d1f45192f8a1605c3ab4e906f2b062800' END)
       OR cardinality(objects)<>(CASE expected WHEN 52 THEN 142 WHEN 51 THEN 141 WHEN 50 THEN 137 ELSE 134 END)
       OR table_count<>(CASE expected WHEN 52 THEN 125 WHEN 51 THEN 124 WHEN 50 THEN 120 ELSE 117 END) OR sequence_count<>13
       OR EXISTS (SELECT FROM pg_class c WHERE c.relnamespace=ns
                  AND c.relkind IN ('r','S','v','m','f','p') AND (
                      (c.relkind IN ('r','S') AND (c.relowner<>current_user::regrole OR c.relrowsecurity))
                      OR CASE WHEN c.relkind='S'
                          THEN has_sequence_privilege(reader_id,c.oid,'SELECT,USAGE,UPDATE')
                          ELSE has_table_privilege(reader_id,c.oid,
                                'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
                               OR has_any_column_privilege(reader_id,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')
                         END))
    THEN RAISE EXCEPTION 'unexpected inventory, object ownership or prior access'; END IF;

    EXECUTE format('GRANT SELECT ON TABLE %s TO sr_cloud_read',tables_sql);
    EXECUTE format('GRANT SELECT ON SEQUENCE %s TO sr_cloud_read',sequences_sql);
    IF objects IS DISTINCT FROM (SELECT array_agg(oid ORDER BY oid) FROM pg_class
                                  WHERE relnamespace=ns AND relkind IN ('r','S','p','f'))
       OR EXISTS (SELECT FROM pg_class c WHERE c.oid=ANY(objects) AND
            CASE WHEN c.relkind='S' THEN
                 has_sequence_privilege(reader_id,c.oid,'SELECT') IS DISTINCT FROM (c.relpersistence='p')
                 OR has_sequence_privilege(reader_id,c.oid,'USAGE,UPDATE,SELECT WITH GRANT OPTION')
            ELSE has_table_privilege(reader_id,c.oid,'SELECT') IS DISTINCT FROM (c.relpersistence='p')
                 OR has_any_column_privilege(reader_id,c.oid,'SELECT') IS DISTINCT FROM (c.relpersistence='p')
                 OR has_table_privilege(reader_id,c.oid,
                     'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN,SELECT WITH GRANT OPTION')
                 OR has_any_column_privilege(reader_id,c.oid,
                     'INSERT,UPDATE,REFERENCES,SELECT WITH GRANT OPTION')
            END)
    THEN RAISE EXCEPTION 'incomplete or excessive cloud reader grants'; END IF;
END
$grants$;
