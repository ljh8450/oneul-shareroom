-- Stop B dispatch in a caller-owned transaction. This cannot retract an
-- already committed HTTP request. Verify the worker has drained separately.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.cloud_stop = 'transaction';

DO $stop$
DECLARE
    owned_job bigint;
BEGIN
    IF current_setting('sr.cloud_stop',true) IS DISTINCT FROM 'transaction'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user<>session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname='pg_cron')))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock'
                      AND nspowner=current_user::regrole)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid='sr_cloud_clock.status'::regclass
                      AND relkind='r' AND relowner=current_user::regrole)
    THEN RAISE EXCEPTION 'unexpected clock stop target'; END IF;
    SELECT job_id INTO STRICT owned_job FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF NOT EXISTS (SELECT FROM cron.job WHERE jobid=owned_job AND jobname='oneul-cloud-tick'
                   AND database=current_database() AND username=current_user
                   AND command='SELECT sr_cloud_clock.dispatch()' AND schedule='* * * * *')
    THEN RAISE EXCEPTION 'clock identity mismatch'; END IF;
    UPDATE sr_cloud_clock.status SET stopped=true, outcome='stopped' WHERE id=1;
    PERFORM cron.alter_job(owned_job,active := false);
    IF NOT EXISTS (SELECT FROM cron.job WHERE jobid=owned_job AND jobname='oneul-cloud-tick'
                   AND database=current_database() AND username=current_user
                   AND command='SELECT sr_cloud_clock.dispatch()' AND NOT active)
    THEN RAISE EXCEPTION 'clock stop verification failed'; END IF;
END
$stop$;
