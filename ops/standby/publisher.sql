\set ON_ERROR_STOP on
-- Run on the validated publisher only, after B is prepared. No replication slot is allocated here.
BEGIN;
\ir layout.sql
DO $$
DECLARE targets text;
BEGIN
    IF current_setting('wal_level') <> 'logical'
       OR NOT EXISTS (SELECT FROM shareroom_pilot.service_measurement WHERE singleton)
       OR current_setting('max_replication_slots')::int - (SELECT count(*) FROM pg_replication_slots) < 3
       OR current_setting('max_wal_senders')::int - (SELECT count(*) FROM pg_stat_replication) < 3
       OR EXISTS (SELECT FROM pg_replication_slots WHERE slot_name='sr_v48_slot')
    THEN RAISE EXCEPTION 'Insufficient publisher capacity or wrong source'; END IF;
    SELECT string_agg(format('shareroom_pilot.%I',name),', ' ORDER BY name) INTO targets FROM sr_guard.layout;
    EXECUTE format('CREATE PUBLICATION sr_v48_pub FOR TABLE sr_guard.pulse, %s', targets);
    IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='sr_stream' AND rolreplication AND rolcanlogin
                      AND NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolbypassrls))
       OR NOT has_schema_privilege('sr_stream','shareroom_pilot','USAGE')
    THEN RAISE EXCEPTION 'Missing isolated replication role'; END IF;
    GRANT USAGE ON SCHEMA sr_guard TO sr_stream;
    EXECUTE format('GRANT SELECT ON sr_guard.pulse, %s TO sr_stream',targets);
END $$;

CREATE FUNCTION sr_guard.beat() RETURNS void LANGUAGE plpgsql
SET search_path = pg_catalog AS $$
DECLARE snapshot jsonb;
BEGIN
    SELECT jsonb_object_agg(s.sequencename, coalesce(s.last_value,0)) INTO snapshot
      FROM pg_sequences s JOIN pg_namespace n ON n.nspname=s.schemaname
      JOIN pg_class c ON c.relnamespace=n.oid AND c.relname=s.sequencename
     WHERE s.schemaname='shareroom_pilot' AND c.relpersistence='p' AND c.relkind='S'
       AND s.increment_by=1 AND NOT s.cycle
       AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(c.oid,'SELECT') ELSE false END;
    IF snapshot IS NULL OR (SELECT count(*) FROM jsonb_object_keys(snapshot)) <> 13 THEN
        RAISE EXCEPTION 'Incomplete sequence sample'; END IF;
    INSERT INTO sr_guard.pulse AS p VALUES (true,1,clock_timestamp(),snapshot)
    ON CONFLICT (singleton) DO UPDATE SET tick=p.tick+1, sampled_at=excluded.sampled_at, sequences=excluded.sequences;
END $$;
REVOKE ALL ON FUNCTION sr_guard.beat() FROM PUBLIC;
SELECT sr_guard.beat();
COMMIT;
