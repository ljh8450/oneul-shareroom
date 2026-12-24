-- B only. Caller-owned transaction after a manual dispatch and verified
-- capture, with enough time left for the next minute and its HTTP timeout.
-- Repeated activation or resuming an operator-stopped job is refused.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.cloud_start = 'transaction';

DO $start$
DECLARE
    tick sr_cloud_clock.status%ROWTYPE;
    owner_id oid := current_user::regrole;
    reviewed_at timestamptz;
    cmd constant text := 'SELECT sr_cloud_clock.dispatch()';
BEGIN
    IF current_setting('sr.cloud_start',true) IS DISTINCT FROM 'transaction'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user<>session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres'
                AND (SELECT count(*) FROM pg_extension WHERE extname IN
                  ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN
                  ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock' AND nspowner=owner_id)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid='sr_cloud_clock.status'::regclass
                      AND relkind='r' AND relowner=owner_id AND NOT (relhasrules OR relhastriggers))
       OR NOT EXISTS (SELECT FROM pg_proc WHERE oid='sr_cloud_clock.dispatch()'::regprocedure
                      AND proowner=owner_id AND NOT prosecdef AND proconfig=ARRAY['search_path=pg_catalog'])
       OR to_regprocedure('sr_cloud_clock.renew()') IS NULL
       OR EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
                  WHERE n.oid='sr_cloud_clock'::regnamespace AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
                  aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                  WHERE p.oid='sr_cloud_clock.dispatch()'::regprocedure AND a.grantee<>owner_id)
    THEN RAISE EXCEPTION 'unexpected cloud activation target or privileges'; END IF;

    SELECT * INTO STRICT tick FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    reviewed_at := clock_timestamp();
    IF tick.stopped OR tick.outcome<>'queued' OR tick.request_id IS NULL
       OR tick.queued<1 OR tick.queued_at IS NULL
       OR NOT EXISTS (SELECT FROM cron.job WHERE jobid=tick.job_id AND jobname='oneul-cloud-tick'
                      AND database=current_database() AND username=current_user
                      AND command=cmd AND schedule='* * * * *' AND NOT active)
       OR NOT EXISTS (SELECT FROM sr_cloud.state WHERE id=1
                      AND active AND isfinite(expires) AND expires>reviewed_at+interval '120 seconds'
                      AND runs>=1 AND used>=8388608 AND used::numeric+16384<=budget
                      AND failures=0 AND reason='ok'
                      AND root COLLATE "C" ~ '^[0-9a-f]{64}$' AND pin COLLATE "C" ~ '^[0-9a-f]{64}$'
                      AND last_nonce=floor(extract(epoch FROM tick.queued_at))
                      AND last_ok BETWEEN tick.queued_at AND reviewed_at
                      AND last_ok-snapshot BETWEEN interval '-5 seconds' AND interval '60 seconds'
                      AND reviewed_at-snapshot BETWEEN interval '-5 seconds' AND interval '120 seconds')
    THEN RAISE EXCEPTION 'inactive owned job and fresh matching manual capture required'; END IF;
    PERFORM cron.alter_job(tick.job_id,active := true);
    IF NOT EXISTS (SELECT FROM cron.job WHERE jobid=tick.job_id AND jobname='oneul-cloud-tick'
                   AND database=current_database() AND username=current_user
                   AND command=cmd AND schedule='* * * * *' AND active)
    THEN RAISE EXCEPTION 'clock activation verification failed'; END IF;
END
$start$;
