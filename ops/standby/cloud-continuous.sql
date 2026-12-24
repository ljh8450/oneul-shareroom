-- Operator opt-in only after recovery and usage checks. Caller-supplied
-- sr.cloud_daily_bytes=0 turns off renewal, without extending the current term.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.cloud_confirm = 'transaction';
DO $opt_in$
DECLARE
    allowance text := current_setting('sr.cloud_daily_bytes',true);
    expected_job bigint;
    boundary timestamptz;
BEGIN
    IF current_setting('sr.cloud_confirm',true) IS DISTINCT FROM 'transaction'
       OR current_user<>session_user
       OR NOT ((current_user='postgres' AND current_database()='postgres')
               OR (current_user='sr_trial_admin' AND current_database()='offline_trial'))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR coalesce(allowance,'') !~ '^(0|[1-9][0-9]{7})$'
       OR (allowance<>'0' AND allowance::int NOT BETWEEN 25165824 AND 41943040)
    THEN RAISE EXCEPTION 'unexpected continuous policy'; END IF;
    SELECT job_id INTO STRICT expected_job FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF allowance<>'0' THEN
        SELECT expires INTO boundary FROM sr_cloud.state WHERE id=1 AND active
          AND isfinite(expires) AND expires>clock_timestamp() AND runs>=2
          AND used<=budget AND failures=0 AND reason='ok'
          AND clock_timestamp()-snapshot BETWEEN interval '-5 seconds' AND interval '120 seconds';
        IF boundary IS NULL OR NOT EXISTS (SELECT FROM sr_cloud_clock.status WHERE id=1 AND NOT stopped)
           OR NOT EXISTS (SELECT FROM cron.job WHERE jobid=expected_job AND jobname='oneul-cloud-tick'
                         AND database=current_database() AND username=current_user AND active
                         AND schedule='* * * * *' AND command='SELECT sr_cloud_clock.dispatch()')
        THEN RAISE EXCEPTION 'successful active trial required'; END IF;
    END IF;
    UPDATE sr_cloud_clock.status SET daily_bytes=allowance::int, renew_at=boundary WHERE id=1;
END
$opt_in$;
