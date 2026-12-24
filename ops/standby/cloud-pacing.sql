-- B only. Use one caller-owned transaction. To restore the previous body,
-- run SET LOCAL sr.pace_guard='restore' in that transaction before this file.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.pace_transaction = 'on';
DO $upgrade$
DECLARE
    mode text := coalesce(nullif(current_setting('sr.pace_guard',true),''),'install');
    original constant text := '250aa737157e3bae528c816e2bd843f3eaad9faca54cf2a700e15dc995c36f02';
    guarded constant text := 'ba877888e89e24bbf4b69b21e094c7b966980f7f4d5b0122c0d7299c1c2bd2b4';
    marker constant text := '        IF verdict=''ready'' THEN';
    addition constant text := replace($body$        -- A planned wait is never a commit. Keep observing each minute and
        -- leave the HTTP receipt, nonce, allowance and recovery point alone.
        IF verdict='ready' AND tick.daily_bytes=33554432 AND tick.outcome IN ('queued','paced') THEN
            DECLARE
                decision_at timestamptz := clock_timestamp();
                minute_at timestamptz := date_trunc('minute',decision_at,'UTC');
            BEGIN
                IF EXISTS (
                    SELECT FROM sr_cloud.state s JOIN net._http_response r ON r.id=tick.request_id
                    CROSS JOIN LATERAL (
                        SELECT ceil(extract(epoch FROM s.expires-minute_at)/60) AS n,
                               s.budget::numeric-s.used AS free,
                               extract(epoch FROM minute_at-date_trunc('minute',tick.queued_at,'UTC'))/60 AS lag_minutes
                    ) f
                    WHERE s.id=1 AND s.active AND s.runs>0 AND s.failures=0 AND s.reason='ok'
                      AND s.changed>=0 AND s.expires=tick.renew_at
                      AND s.expires>decision_at AND s.expires<=decision_at+interval '24 hours'
                      AND tick.last_tick>=minute_at-interval '1 minute' AND tick.last_tick<minute_at
                      AND s.last_nonce=floor(extract(epoch FROM tick.queued_at))
                      AND s.last_ok BETWEEN tick.queued_at AND decision_at
                      AND s.snapshot BETWEEN tick.queued_at-interval '5 seconds' AND decision_at
                      AND s.snapshot>decision_at-interval '150 seconds'
                      AND r.status_code=204 AND r.timed_out=false
                      AND ((tick.outcome='queued' AND f.lag_minutes=1)
                        OR (tick.outcome='paced' AND f.lag_minutes=2))
                      -- Allow 60 KiB per ordinary change plus one full AI hold.
                      -- Quiet commits can run faster while protecting that floor.
                      AND f.lag_minutes <
                          CASE WHEN f.free>=f.n*61440+1163264
                                 OR (s.changed=0 AND f.free>=ceil(f.n/3)*61440+1163264) THEN 1
                               WHEN f.free>=ceil(f.n/2)*61440+1163264 THEN 2
                               ELSE 3 END
                ) THEN
                    verdict := 'paced';
                END IF;
            END;
        END IF;
$body$,chr(13),'');
    target pg_proc%ROWTYPE;
    src text;
    digest text;
BEGIN
    IF current_setting('sr.pace_transaction',true) IS DISTINCT FROM 'on'
       OR mode NOT IN ('install','restore')
       OR current_user<>session_user OR current_setting('server_version_num')::int/10000<>17
       OR NOT ((current_database()='postgres' AND current_user='postgres'
               AND (SELECT count(*) FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock' AND nspowner=current_user::regrole)
    THEN RAISE EXCEPTION 'unexpected dispatch upgrade target'; END IF;
    PERFORM 1 FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'missing clock'; END IF;
    SELECT * INTO STRICT target FROM pg_proc WHERE oid='sr_cloud_clock.dispatch()'::regprocedure;
    src := replace(target.prosrc,chr(13),'');
    digest := encode(sha256(convert_to(src,'UTF8')),'hex');
    IF target.proowner<>current_user::regrole OR target.prosecdef
       OR target.proconfig IS DISTINCT FROM ARRAY['search_path=pg_catalog']
       OR target.prolang<>(SELECT oid FROM pg_language WHERE lanname='plpgsql')
       OR EXISTS (SELECT FROM aclexplode(coalesce(target.proacl,acldefault('f',target.proowner))) a
                  WHERE a.grantee<>target.proowner)
       OR digest<>(CASE WHEN mode='restore' THEN guarded ELSE original END)
    THEN RAISE EXCEPTION 'unexpected dispatch version or privileges'; END IF;
    -- Preserve all preflight checks and the original enqueue path.
    src := CASE WHEN mode='restore' THEN replace(src,addition||marker,marker)
                ELSE replace(src,marker,addition||marker) END;
    IF encode(sha256(convert_to(src,'UTF8')),'hex')<>(CASE WHEN mode='restore' THEN original ELSE guarded END)
    THEN RAISE EXCEPTION 'unexpected replacement body'; END IF;
    EXECUTE format('CREATE OR REPLACE FUNCTION sr_cloud_clock.dispatch() RETURNS void
        LANGUAGE plpgsql SECURITY INVOKER SET search_path=pg_catalog AS %L',src);
    IF NOT EXISTS (SELECT FROM pg_proc WHERE oid=target.oid AND proowner=target.proowner
                   AND proacl IS NOT DISTINCT FROM target.proacl AND NOT prosecdef
                   AND proconfig=target.proconfig AND prosrc=src)
    THEN RAISE EXCEPTION 'dispatch upgrade postcondition'; END IF;
END
$upgrade$;
