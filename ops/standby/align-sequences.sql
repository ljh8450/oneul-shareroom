\set ON_ERROR_STOP on
-- Only a fenced, already stopped B. Not a failover switch.
\if :{?reviewed_apply_errors}
\else
\set reviewed_apply_errors 0
\endif
-- Provide -v original_fenced=on -v reviewed_recovery_point=on -v external_workers_stopped=on after verification.
BEGIN;
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='45s';
SELECT set_config('sr.fenced', :'original_fenced', true),
       set_config('sr.reviewed', :'reviewed_recovery_point', true),
       set_config('sr.stopped', :'external_workers_stopped', true),
       set_config('sr.expected_errors', :'reviewed_apply_errors', true);
DO $$
DECLARE item record; floor_value bigint; observed bigint; sample jsonb; checked integer := 0;
BEGIN
    IF current_setting('sr.fenced') <> 'on' OR current_setting('sr.reviewed') <> 'on' OR current_setting('sr.stopped') <> 'on'
       OR sr_guard.b_fenced() IS NOT TRUE
       OR EXISTS (SELECT FROM pg_publication WHERE pubname='sr_v48_pub')
       OR NOT EXISTS (SELECT FROM pg_subscription s WHERE NOT s.subenabled AND s.subname='sr_v48_sub'
                      AND s.subdbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                      AND s.subpublications=ARRAY['sr_v48_pub']::text[] AND s.subslotname='sr_v48_slot'
                      AND (SELECT count(*) FROM pg_subscription_rel WHERE srsubid=s.oid)=117
                      AND (SELECT count(*) FROM pg_subscription_rel r JOIN pg_class c ON r.srrelid=c.oid
                       WHERE r.srsubid=s.oid AND r.srsubstate='r'
                        AND ((c.relnamespace='shareroom_pilot'::regnamespace AND c.relname IN (SELECT name FROM sr_guard.layout))
                              OR r.srrelid='sr_guard.pulse'::regclass))=117)
       OR EXISTS (SELECT FROM pg_stat_subscription WHERE subname='sr_v48_sub' AND pid IS NOT NULL)
    THEN RAISE EXCEPTION 'Unreviewed or incomplete standby'; END IF;
    -- A source outage can itself increment apply_error_count. Never clear the counter to pass.
    IF NOT EXISTS (SELECT FROM pg_stat_subscription_stats WHERE subname='sr_v48_sub'
                     AND sync_error_count=0 AND apply_error_count=current_setting('sr.expected_errors')::bigint)
    THEN RAISE EXCEPTION 'Subscription errors need independent investigation'; END IF;
    SELECT sequences INTO STRICT sample FROM sr_guard.pulse;
    FOR item IN
        SELECT s.oid,s.relname,t.relname AS owner_table,a.attname,sq.last_value
        FROM pg_class s JOIN pg_sequences sq ON sq.schemaname='shareroom_pilot' AND sq.sequencename=s.relname
        LEFT JOIN pg_depend d ON d.objid=s.oid AND d.classid='pg_class'::regclass AND d.deptype IN ('i','a')
          AND d.refclassid='pg_class'::regclass
        LEFT JOIN pg_class t ON t.oid=d.refobjid AND t.relnamespace='shareroom_pilot'::regnamespace
        LEFT JOIN pg_attribute a ON a.attrelid=t.oid AND a.attnum=d.refobjsubid
        WHERE s.relnamespace='shareroom_pilot'::regnamespace AND s.relkind='S' AND s.relpersistence='p'
          AND sq.increment_by=1 AND NOT sq.cycle ORDER BY s.relname
    LOOP
        observed := (sample->>item.relname::text)::bigint;
        IF observed IS NULL OR observed < 0 THEN RAISE EXCEPTION 'Missing sequence sample'; END IF;
        IF item.relname='team_notice_generation' THEN
            SELECT greatest(
                (SELECT max(generation) FROM shareroom_pilot.team_notice_events),
                (SELECT max(greatest(generation,activation)) FROM shareroom_pilot.team_notice_publications),
                (SELECT max(greatest(schedule_since,role_since,assignment_since)) FROM shareroom_pilot.team_notice_choices),
                (SELECT max(greatest(schedule_since,role_since,assignment_since)) FROM shareroom_pilot.team_notice_policies)
            ) INTO floor_value;
        ELSIF item.attname IS NOT NULL THEN
            EXECUTE format('SELECT max(%I) FROM shareroom_pilot.%I',item.attname,item.owner_table) INTO floor_value;
        ELSE RAISE EXCEPTION 'Unknown sequence ownership'; END IF;
        -- RESTART is transactional. Do not regress behind a local value, applied data, or a sampled value.
        EXECUTE format('ALTER SEQUENCE shareroom_pilot.%I RESTART WITH %s',item.relname,
            greatest(observed,floor_value,item.last_value,0)+1);
        checked := checked+1;
    END LOOP;
    IF checked<>13 THEN RAISE EXCEPTION 'Invalid sequence inventory'; END IF;
END $$;
COMMIT;
