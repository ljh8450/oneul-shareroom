\set ON_ERROR_STOP on
-- Run as the migration owner after a DBA has created sr_archive NOLOGIN (without memberships).
-- An existing role, default privileges and the application role must be audited independently.
BEGIN;
SET LOCAL search_path=pg_catalog;
DO $$
DECLARE targets text;
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='sr_archive' AND NOT
            (rolcanlogin OR rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls OR rolreplication))
       OR EXISTS (SELECT FROM pg_auth_members WHERE member='sr_archive'::regrole)
       OR NOT has_schema_privilege('sr_archive','shareroom_pilot','USAGE')
    THEN RAISE EXCEPTION 'Dedicated archive role required'; END IF;
    IF (SELECT count(*) FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
            AND relkind='r' AND relpersistence='p' AND relname<>'flyway_schema_history')<>116
       -- The planner can reorder WHERE predicates. Never run a sequence check on another relation.
       OR EXISTS (SELECT FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
           AND CASE relkind
               WHEN 'S' THEN has_sequence_privilege('sr_archive',oid,'USAGE,UPDATE')
               WHEN 'r' THEN relrowsecurity OR has_table_privilege('sr_archive',oid,'INSERT,UPDATE,DELETE,TRUNCATE')
                            OR has_any_column_privilege('sr_archive',oid,'INSERT,UPDATE')
               ELSE false END)
    THEN RAISE EXCEPTION 'Check archive schema and existing grants'; END IF;
    SELECT string_agg(format('shareroom_pilot.%I',relname),', ' ORDER BY relname) INTO targets
    FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='r';
    EXECUTE format('GRANT SELECT ON TABLE %s TO sr_archive', targets);
    GRANT SELECT ON ALL SEQUENCES IN SCHEMA shareroom_pilot TO sr_archive;
END $$;
COMMIT;
