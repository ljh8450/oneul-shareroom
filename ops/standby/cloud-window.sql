-- Install after cloud-start.sql, on B only. Execute as one caller-owned transaction.
-- No new jobs, credentials, permissions, traffic routes or copies of application rows.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.window_upgrade = 'transaction';

DO $check$
DECLARE
    owned bigint;
BEGIN
    IF current_setting('sr.window_upgrade',true) IS DISTINCT FROM 'transaction'
       OR current_user<>session_user OR current_setting('server_version_num')::int/10000<>17
       OR NOT ((current_database()='postgres' AND current_user='postgres'
               AND (SELECT count(*) FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR to_regclass('sr_cloud_clock.samples') IS NOT NULL
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock' AND nspowner=current_user::regrole)
       OR NOT EXISTS (SELECT FROM pg_proc WHERE oid='sr_cloud_clock.dispatch()'::regprocedure
            AND proowner=current_user::regrole AND NOT prosecdef AND proconfig=ARRAY['search_path=pg_catalog']
            AND encode(sha256(convert_to(replace(prosrc,chr(13),''),'UTF8')),'hex')=
                'd3e94c87cf85af68746efdfb8d8b66864207231ef946d915d04a429d5b3edc5c')
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
              aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
           WHERE p.oid='sr_cloud_clock.dispatch()'::regprocedure AND a.grantee<>current_user::regrole)
       OR NOT has_table_privilege('net._http_response','SELECT')
    THEN RAISE EXCEPTION 'unexpected clock or installation state'; END IF;
    SELECT job_id INTO owned FROM sr_cloud_clock.status WHERE id=1 AND NOT stopped FOR UPDATE;
    IF NOT EXISTS (SELECT FROM cron.job WHERE jobid=owned AND jobname='oneul-cloud-tick'
                   AND database=current_database() AND username=current_user
                   AND command='SELECT sr_cloud_clock.dispatch()' AND schedule='* * * * *' AND active)
    THEN RAISE EXCEPTION 'active scheduled clock required'; END IF;
END
$check$;

-- One private aggregate per UTC minute. A missed minute is an unknown interval.
-- Slots wrap after 72 hours. The timestamp, not the slot, identifies the observation.
CREATE TABLE sr_cloud_clock.samples (
    minute_slot integer PRIMARY KEY CHECK (minute_slot BETWEEN 0 AND 4319),
    checked_at timestamptz NOT NULL,
    runs bigint NOT NULL,
    snapshot timestamptz,
    prior_age_ms bigint,
    age_ms bigint,
    level text NOT NULL CHECK (level IN ('missing','ok','warning','urgent','breach')),
    last_http integer,
    timed_out boolean,
    outcome text NOT NULL,
    consecutive integer NOT NULL,
    request_id bigint
);
REVOKE ALL ON sr_cloud_clock.samples FROM PUBLIC;
DO $acl$
DECLARE who name;
BEGIN
    FOR who IN SELECT rolname FROM pg_roles WHERE rolname IN ('anon','authenticated','service_role')
    LOOP
        EXECUTE format('REVOKE ALL ON sr_cloud_clock.samples FROM %I',who);
    END LOOP;
    IF EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
               WHERE c.oid='sr_cloud_clock.samples'::regclass AND a.grantee<>current_user::regrole)
       OR has_table_privilege('sr_cloud_writer','sr_cloud_clock.samples','SELECT,INSERT,UPDATE,DELETE')
    THEN RAISE EXCEPTION 'unexpected sample privileges'; END IF;
END
$acl$;

CREATE OR REPLACE FUNCTION sr_cloud_clock.dispatch() RETURNS void
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog AS $dispatch$
DECLARE
    tick sr_cloud_clock.status%ROWTYPE;
    verdict text := 'state-error';
    sent_at timestamptz;
    stamp text;
    signature text;
    request bigint;
    failed boolean := false;
    observed_at timestamptz;
BEGIN
    IF current_user<>session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres')
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_catalog.pg_extension WHERE extname='pg_net')))
    THEN RAISE EXCEPTION 'unexpected dispatch session'; END IF;
    SELECT * INTO STRICT tick FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF tick.stopped THEN RETURN; END IF;
    BEGIN
        PERFORM sr_cloud_clock.renew();
        -- Mirror the Edge worker's initial reservation. Only the worker can
        -- debit the allowance, reserve for a changed payload or accept a nonce.
        SELECT CASE WHEN NOT active THEN 'inactive'
                    WHEN NOT isfinite(expires) OR expires<=clock_timestamp() THEN 'expired'
                    WHEN failures>=5 OR failures<0 OR runs<0 THEN 'paused'
                    -- A worker that could not reserve the change allowance already
                    -- consumed one attempt. Wait for renewal instead of tripping
                    -- the permanent five-failure guard. Never erase an error.
                    WHEN runs>0 AND (reason='budget' OR failures=4)
                         AND budget-used<1163264 THEN 'budget'
                    WHEN used<0 OR used::numeric+
                         (CASE WHEN runs=0 THEN 8388608 ELSE 16384 END)>budget THEN 'budget'
                    WHEN last_nonce>=floor(extract(epoch FROM clock_timestamp())) THEN 'replay'
                    ELSE 'ready' END
        INTO STRICT verdict FROM sr_cloud.state WHERE id=1;
        IF verdict='ready' THEN
            verdict := 'signature-error';
            sent_at := clock_timestamp();
            stamp := floor(extract(epoch FROM sent_at))::bigint::text;
            -- The signing key stays inside Vault's SELECT. It never enters
            -- the cron command, a URL, the request queue or the status row.
            SELECT encode(extensions.hmac('oneul-cloud-v1|' || stamp,decrypted_secret,'sha256'),'hex')
              INTO STRICT signature FROM vault.decrypted_secrets
             WHERE name='oneul_cloud_tick' AND decrypted_secret COLLATE "C" ~ '^[0-9a-f]{64}$';
            verdict := 'queue-error';
            SELECT net.http_post(
                url := 'https://' || tick.project_ref || '.supabase.co/functions/v1/oneul-cloud-sync',
                body := '{}'::jsonb,
                headers := jsonb_build_object('x-oneul-time',stamp,'x-oneul-mac',signature),
                timeout_milliseconds := 50000
            ) INTO STRICT request;
            IF request IS NULL THEN RAISE EXCEPTION 'missing request id'; END IF;
            verdict := 'queued';
        END IF;
    EXCEPTION WHEN OTHERS THEN
        -- Suppress provider details. A failed subtransaction enqueues nothing.
        failed := true;
        IF verdict NOT IN ('signature-error','queue-error') OR verdict IS NULL THEN
            verdict := 'state-error';
        END IF;
    END;
    -- Read the preceding response only. The request for this tick is not
    -- visible to pg_net until commit. Never inspect or retain bodies or headers.
    BEGIN
        observed_at := clock_timestamp();
        INSERT INTO sr_cloud_clock.samples AS m
            (minute_slot,checked_at,runs,snapshot,prior_age_ms,age_ms,level,last_http,
             timed_out,outcome,consecutive,request_id)
        SELECT (floor(extract(epoch FROM observed_at)/60)::bigint % 4320)::int,
               observed_at,s.runs,s.snapshot,s.prior_age_ms,
               ceil(extract(epoch FROM observed_at-s.snapshot)*1000)::bigint,
               CASE WHEN s.snapshot IS NULL OR s.snapshot>observed_at+interval '5 seconds' THEN 'missing'
                    WHEN observed_at-s.snapshot>interval '300 seconds' THEN 'breach'
                    WHEN observed_at-s.snapshot>=interval '240 seconds' THEN 'urgent'
                    WHEN observed_at-s.snapshot>=interval '120 seconds' THEN 'warning'
                    ELSE 'ok' END,
               r.status_code,r.timed_out,verdict,s.failures,tick.request_id
          FROM sr_cloud.state s LEFT JOIN net._http_response r ON r.id=tick.request_id
         WHERE s.id=1
        ON CONFLICT (minute_slot) DO UPDATE SET
             checked_at=excluded.checked_at,runs=excluded.runs,snapshot=excluded.snapshot,
             prior_age_ms=excluded.prior_age_ms,age_ms=excluded.age_ms,level=excluded.level,
             last_http=excluded.last_http,timed_out=excluded.timed_out,outcome=excluded.outcome,
             consecutive=excluded.consecutive,request_id=excluded.request_id
         WHERE m.checked_at<=excluded.checked_at;
    EXCEPTION WHEN OTHERS THEN
        -- Observability failures must not roll back a successful dispatch.
        failed := true;
    END;
    UPDATE sr_cloud_clock.status
       SET last_tick=clock_timestamp(), outcome=verdict,
           queued_at=CASE WHEN verdict='queued' THEN sent_at ELSE queued_at END,
           request_id=CASE WHEN verdict='queued' THEN request ELSE request_id END,
           queued=queued+(verdict='queued')::int, failures=failures+failed::int,
           last_failure=CASE WHEN failed THEN clock_timestamp() ELSE last_failure END
     WHERE id=1;
END
$dispatch$;
