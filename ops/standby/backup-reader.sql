\set ON_ERROR_STOP on
-- Run as the migration owner after a DBA has created sr_archive NOLOGIN (without memberships).
-- An existing role, default privileges and the application role must be audited independently.
BEGIN;
SET LOCAL search_path=pg_catalog;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='20s';
DO $$
DECLARE
    tables_sql text;
    sequences_sql text;
    inventory text;
    objects oid[];
    expected integer := coalesce(current_setting('sr.archive_schema',true)::integer,48);
BEGIN
    IF current_setting('server_version_num')::int / 10000 <> 17
       OR NOT EXISTS (SELECT FROM pg_roles WHERE rolname='sr_archive' AND NOT
            (rolcanlogin OR rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication))
       OR EXISTS (SELECT FROM pg_auth_members WHERE member='sr_archive'::regrole)
       OR NOT has_schema_privilege('sr_archive','shareroom_pilot','USAGE')
       OR has_schema_privilege('sr_archive','shareroom_pilot','CREATE')
       OR has_database_privilege('sr_archive',current_database(),'CREATE')
       OR has_function_privilege('sr_archive',
           'shareroom_pilot.sync_pilot_web_incident(uuid,timestamptz,timestamptz,bigint,boolean)','EXECUTE')
    THEN RAISE EXCEPTION 'Dedicated archive role required'; END IF;

    -- Pinned from archive.expected_records(False) by test_archive.py, including
    -- Flyway and unlogged definitions. Build grants from this same snapshot.
    SELECT encode(sha256(convert_to(string_agg(
               relname::text || ':' || relkind::text || ':' || relpersistence::text,
               E'\n' ORDER BY relname::text COLLATE "C"), 'UTF8')), 'hex'),
           array_agg(oid ORDER BY oid),
           string_agg(format('shareroom_pilot.%I',relname),', ' ORDER BY relname) FILTER (WHERE relkind='r'),
           string_agg(format('shareroom_pilot.%I',relname),', ' ORDER BY relname) FILTER (WHERE relkind='S')
      INTO inventory, objects, tables_sql, sequences_sql
      FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind IN ('r','S','p','f');
    IF expected NOT IN (48,49,50,51,52)
       OR inventory IS DISTINCT FROM (CASE WHEN expected=52
               THEN 'b146045aed52529c0ee404da45c0a8a58d4e5321efed2e42a9a19fc19539f9d7'
               WHEN expected=51
               THEN '5297a42aad8d96e621418f0986d30229a30ddd13b350b878876957523e733cd8'
               WHEN expected=50
               THEN '659ad113ff5b54ba2a51568aec9c2f660cebe306eb714f4f303e87b02782434d'
               ELSE '7d71b05c5fad5745489bc1197b4e3f3d1f45192f8a1605c3ab4e906f2b062800' END)
       OR cardinality(objects)<>(CASE expected WHEN 52 THEN 142 WHEN 51 THEN 141 WHEN 50 THEN 137 ELSE 134 END)
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
           AND relkind IN ('r','S') AND (relowner<>current_user::regrole OR relname::text !~ '^[a-z_0-9]+$'
           -- Keep sequence-specific functions inside CASE, even if the planner reorders filters.
           OR CASE relkind
               WHEN 'S' THEN has_sequence_privilege('sr_archive',oid,'USAGE,UPDATE,SELECT WITH GRANT OPTION')
               WHEN 'r' THEN relrowsecurity OR has_table_privilege('sr_archive',oid,
                                 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN,SELECT WITH GRANT OPTION')
                            OR has_any_column_privilege('sr_archive',oid,
                                 'INSERT,UPDATE,REFERENCES,SELECT WITH GRANT OPTION')
               ELSE true END))
    THEN RAISE EXCEPTION 'Check archive schema and existing grants'; END IF;
    EXECUTE format('GRANT SELECT ON TABLE %s TO sr_archive', tables_sql);
    EXECUTE format('GRANT SELECT ON SEQUENCE %s TO sr_archive', sequences_sql);
    IF objects IS DISTINCT FROM (SELECT array_agg(oid ORDER BY oid) FROM pg_class
          WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind IN ('r','S','p','f'))
       OR EXISTS (SELECT FROM pg_class WHERE oid=ANY(objects) AND
           (CASE relkind WHEN 'r' THEN has_table_privilege('sr_archive',oid,'SELECT')
                         WHEN 'S' THEN has_sequence_privilege('sr_archive',oid,'SELECT') END) IS NOT TRUE)
    THEN RAISE EXCEPTION 'Incomplete archive grants'; END IF;
END $$;
COMMIT;
