\set ON_ERROR_STOP on
-- A admin only. No password in a SQL file. Run once before publisher.sql.
BEGIN;
SET LOCAL search_path=pg_catalog;
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='shareroom_migration')
       OR EXISTS (SELECT FROM pg_roles WHERE rolname='sr_stream')
    THEN RAISE EXCEPTION 'Expected the deployment roles and no existing sr_stream'; END IF;
    CREATE ROLE sr_stream WITH LOGIN REPLICATION CONNECTION LIMIT 3;
    GRANT USAGE ON SCHEMA shareroom_pilot TO sr_stream;
END $$;
COMMIT;
-- The migration owner separately needs CREATE on this database for publication creation.
-- After publication review, set a fresh SCRAM password using psql \password sr_stream.
