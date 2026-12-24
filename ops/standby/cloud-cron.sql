-- B only, one caller-owned transaction. Before substitution, independently
-- pin the destination project and require a full match of [a-z0-9]{20}.
-- Preinstall the extensions and the dedicated oneul_cloud_tick Vault secret.
-- The transaction commits an inactive job. Install cloud-renew.sql before
-- manual dispatch. Only cloud-start.sql activates a verified manual capture.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '20s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.cloud_tick_target = 'PROJECT_REF';

DO $guard$
DECLARE
    target text := current_setting('sr.cloud_tick_target',true);
    owner_id oid := 'sr_cloud_owner'::regrole;
BEGIN
    IF target IS NULL OR target COLLATE "C" !~ '^[a-z0-9]{20}$'
       OR current_setting('server_version_num')::int / 10000 <> 17
       OR current_user<>session_user
       OR NOT ((current_database()='postgres' AND current_user='postgres'
                AND (SELECT count(*) FROM pg_extension WHERE extname IN
                  ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN
                  ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR to_regnamespace('sr_cloud_clock') IS NOT NULL
       OR NOT EXISTS (SELECT FROM pg_roles WHERE oid=owner_id AND NOT rolcanlogin)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud' AND nspowner=owner_id)
       OR NOT EXISTS (SELECT FROM pg_class WHERE oid='sr_cloud.state'::regclass
                      AND relkind='r' AND relowner=owner_id AND relpersistence='p')
       OR NOT has_schema_privilege('sr_cloud','USAGE')
       OR NOT has_table_privilege('sr_cloud.state','SELECT')
       OR EXISTS (SELECT FROM pg_roles WHERE rolname IN ('sr_archive','sr_cloud_read','shareroom_runtime'))
       OR to_regprocedure('extensions.hmac(text,text,text)') IS NULL
    THEN RAISE EXCEPTION 'unexpected cloud clock target, privileges or extensions'; END IF;
    IF EXISTS (SELECT FROM cron.job WHERE jobname='oneul-cloud-tick')
       OR NOT EXISTS (SELECT FROM sr_cloud.state WHERE id=1)
       OR (SELECT count(*)<>1 OR count(*) FILTER
            (WHERE decrypted_secret COLLATE "C" ~ '^[0-9a-f]{64}$')<>1
           FROM vault.decrypted_secrets WHERE name='oneul_cloud_tick')
    THEN RAISE EXCEPTION 'existing clock or missing cloud prerequisites'; END IF;
END
$guard$;

CREATE SCHEMA sr_cloud_clock;
REVOKE ALL ON SCHEMA sr_cloud_clock FROM PUBLIC;
CREATE TABLE sr_cloud_clock.status (
    id integer PRIMARY KEY CHECK (id=1),
    job_id bigint NOT NULL,
    project_ref text COLLATE "C" NOT NULL CHECK (project_ref ~ '^[a-z0-9]{20}$'),
    stopped boolean NOT NULL DEFAULT false,
    last_tick timestamptz,
    outcome text NOT NULL DEFAULT 'installed',
    queued_at timestamptz,
    request_id bigint,
    queued bigint NOT NULL DEFAULT 0,
    failures bigint NOT NULL DEFAULT 0,
    last_failure timestamptz
);
REVOKE ALL ON TABLE sr_cloud_clock.status FROM PUBLIC;

CREATE FUNCTION sr_cloud_clock.dispatch() RETURNS void
LANGUAGE plpgsql SECURITY INVOKER SET search_path = pg_catalog AS $dispatch$
DECLARE
    tick sr_cloud_clock.status%ROWTYPE;
    verdict text := 'state-error';
    sent_at timestamptz;
    stamp text;
    signature text;
    request bigint;
    failed boolean := false;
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
    UPDATE sr_cloud_clock.status
       SET last_tick=clock_timestamp(), outcome=verdict,
           queued_at=CASE WHEN verdict='queued' THEN sent_at ELSE queued_at END,
           request_id=CASE WHEN verdict='queued' THEN request ELSE request_id END,
           queued=queued+(verdict='queued')::int, failures=failures+failed::int,
           last_failure=CASE WHEN failed THEN clock_timestamp() ELSE last_failure END
     WHERE id=1;
END
$dispatch$;
REVOKE ALL ON FUNCTION sr_cloud_clock.dispatch() FROM PUBLIC;

DO $install$
DECLARE
    grantee_name name;
    owner_id oid := current_user::regrole;
    new_job bigint;
    cmd constant text := 'SELECT sr_cloud_clock.dispatch()';
BEGIN
    -- Remove managed defaults only on the three new objects. Unknown ACLs abort.
    FOR grantee_name IN SELECT rolname FROM pg_roles
                         WHERE rolname IN ('anon','authenticated','service_role')
    LOOP
        EXECUTE format('REVOKE ALL ON SCHEMA sr_cloud_clock FROM %I',grantee_name);
        EXECUTE format('REVOKE ALL ON TABLE sr_cloud_clock.status FROM %I',grantee_name);
        EXECUTE format('REVOKE ALL ON FUNCTION sr_cloud_clock.dispatch() FROM %I',grantee_name);
    END LOOP;
    IF EXISTS (SELECT FROM pg_namespace n CROSS JOIN LATERAL aclexplode(n.nspacl) a
               WHERE n.oid='sr_cloud_clock'::regnamespace AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_class c CROSS JOIN LATERAL aclexplode(c.relacl) a
                  WHERE c.oid='sr_cloud_clock.status'::regclass AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM pg_proc p CROSS JOIN LATERAL
                  aclexplode(coalesce(p.proacl,acldefault('f',p.proowner))) a
                  WHERE p.oid='sr_cloud_clock.dispatch()'::regprocedure AND a.grantee<>owner_id)
       OR EXISTS (SELECT FROM cron.job WHERE jobname='oneul-cloud-tick')
    THEN RAISE EXCEPTION 'unsafe clock ACLs or job name collision'; END IF;
    new_job := cron.schedule('oneul-cloud-tick','* * * * *',cmd);
    -- Use the named final argument. The intervening optional arguments are
    -- schedule, command, database and username in Supabase's pg_cron.
    PERFORM cron.alter_job(new_job,active := false);
    IF NOT EXISTS (SELECT FROM cron.job WHERE jobid=new_job AND jobname='oneul-cloud-tick'
                   AND database=current_database() AND username=current_user
                   AND command=cmd AND schedule='* * * * *' AND NOT active)
    THEN RAISE EXCEPTION 'inactive clock verification failed'; END IF;
    INSERT INTO sr_cloud_clock.status(id,job_id,project_ref)
    VALUES (1,new_job,current_setting('sr.cloud_tick_target'));
END
$install$;

-- Private checks. A queue receipt and even HTTP 2xx cannot credit a snapshot.
-- Compare last_tick, outcome, failures and last_failure with sr_cloud.state
-- last_ok and snapshot. Missing or stale snapshot times require investigation.
-- For transport status only, match request_id to net._http_response.id and read
-- status_code and timed_out. Never export response content or queue headers.
-- Review cron.job_run_details retention separately. Only this job_id, username,
-- database and command, finished over 72 hours ago, qualify for bounded cleanup.
