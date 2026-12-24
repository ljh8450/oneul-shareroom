-- Optional B-only upgrade of cloud-pacing.sql. Run in one explicit transaction.
-- Set LOCAL sr.segment_pace_guard='restore' to restore the previous cadence exactly.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.segment_pace_transaction = 'on';
DO $upgrade$
DECLARE
    mode text := coalesce(nullif(current_setting('sr.segment_pace_guard',true),''),'install');
    previous constant text := 'ba877888e89e24bbf4b69b21e094c7b966980f7f4d5b0122c0d7299c1c2bd2b4';
    segmented constant text := '70289055f15972006043ea3a32e0bfccfcd386abcf3d8e35f34e2a1591394fcf';
    prior_body constant text := replace($prior$-- Allow 60 KiB per ordinary change plus one full AI hold.
                      -- Quiet commits can run faster while protecting that floor.
                      AND f.lag_minutes <
                          CASE WHEN f.free>=f.n*61440+1163264
                                 OR (s.changed=0 AND f.free>=ceil(f.n/3)*61440+1163264) THEN 1
                               WHEN f.free>=ceil(f.n/2)*61440+1163264 THEN 2
                               ELSE 3 END$prior$,chr(13),'');
    next_body constant text := replace($next$-- Reserve room for activity late in the day, even after long idle periods.
                      -- Keep the one-minute safety probes and the previous failure path.
                      AND f.lag_minutes <
                          CASE WHEN s.changed=0 AND f.free>=ceil(f.n/2)*16384+1163264 THEN 2
                               ELSE 3 END$next$,chr(13),'');
    target pg_proc%ROWTYPE;
    src text;
    digest text;
BEGIN
    IF current_setting('sr.segment_pace_transaction',true) IS DISTINCT FROM 'on'
       OR mode NOT IN ('install','restore')
       OR current_user<>session_user OR current_setting('server_version_num')::int/10000<>17
       OR NOT ((current_database()='postgres' AND current_user='postgres'
               AND (SELECT count(*) FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock' AND nspowner=current_user::regrole)
    THEN RAISE EXCEPTION 'unexpected segment dispatch upgrade target'; END IF;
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
       OR digest<>(CASE WHEN mode='restore' THEN segmented ELSE previous END)
    THEN RAISE EXCEPTION 'unexpected segment dispatch version or privileges'; END IF;
    src := CASE WHEN mode='restore' THEN replace(src,next_body,prior_body)
                ELSE replace(src,prior_body,next_body) END;
    IF encode(sha256(convert_to(src,'UTF8')),'hex')<>(CASE WHEN mode='restore' THEN previous ELSE segmented END)
    THEN RAISE EXCEPTION 'unexpected replacement body'; END IF;
    EXECUTE format('CREATE OR REPLACE FUNCTION sr_cloud_clock.dispatch() RETURNS void
        LANGUAGE plpgsql SECURITY INVOKER SET search_path=pg_catalog AS %L',src);
    IF NOT EXISTS (SELECT FROM pg_proc WHERE oid=target.oid AND proowner=target.proowner
                   AND proacl IS NOT DISTINCT FROM target.proacl AND NOT prosecdef
                   AND proconfig=target.proconfig AND prosrc=src)
    THEN RAISE EXCEPTION 'segment dispatch upgrade postcondition'; END IF;
END
$upgrade$;
