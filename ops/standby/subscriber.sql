\set ON_ERROR_STOP on
-- Prepare only a new, never-served V48 database B. Do not reuse an existing application.
\ir check-logs.sql
BEGIN;
\ir layout.sql
\ir b-fenced.sql
DO $$
DECLARE app_table name; occupied boolean;
BEGIN
    IF NOT pg_has_role('pg_create_subscription','USAGE') OR NOT has_database_privilege(current_database(),'CREATE')
       OR sr_guard.b_fenced() IS NOT TRUE
       OR EXISTS (SELECT FROM pg_subscription WHERE subdbid=(SELECT oid FROM pg_database WHERE datname=current_database()))
       OR EXISTS (SELECT FROM pg_publication WHERE pubname='sr_v48_pub')
       OR NOT EXISTS (SELECT FROM shareroom_pilot.service_measurement WHERE singleton)
    THEN RAISE EXCEPTION 'Not an eligible empty subscriber'; END IF;
    FOR app_table IN SELECT name FROM sr_guard.layout WHERE name <> 'service_measurement' LOOP
        EXECUTE format('SELECT EXISTS (SELECT FROM shareroom_pilot.%I)', app_table) INTO occupied;
        IF occupied THEN RAISE EXCEPTION 'Subscriber has application rows'; END IF;
    END LOOP;
    -- V39, V41 and V42 create the only allowed migration seed. The publisher supplies the canonical row.
    DELETE FROM shareroom_pilot.service_measurement WHERE singleton;
END $$;
COMMIT;
