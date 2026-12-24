-- B only. Use one caller-owned transaction. To restore the previous body,
-- run SET LOCAL sr.renew_guard='restore' in that transaction before this file.
SET LOCAL search_path = pg_catalog, pg_temp;
SET LOCAL statement_timeout = '15s';
SET LOCAL lock_timeout = '3s';
SET LOCAL sr.guard_transaction = 'on';
DO $upgrade$
DECLARE
    mode text := coalesce(nullif(current_setting('sr.renew_guard',true),''),'install');
    original constant text := '054a8708626d97bbaa7c41309231bb263687b0f5bc79f39409d68ef050afaf2d';
    guarded constant text := '96b05e74de7072b0fdef416b1f5f2b0c580a99cf32ac995cc969fbbf2e30bb26';
    marker constant text := '    IF policy.daily_bytes=0 OR policy.stopped OR policy.renew_at IS NULL';
    addition constant text := replace($body$    IF policy.daily_bytes>0 AND NOT policy.stopped AND isfinite(policy.renew_at) THEN
        DECLARE
            left_to_wait interval := policy.renew_at-clock_timestamp();
        BEGIN
            IF left_to_wait>interval '0' AND left_to_wait<=interval '4 seconds' THEN
                PERFORM pg_sleep(extract(epoch FROM left_to_wait)::double precision);
            END IF;
        END;
    END IF;
$body$,chr(13),'');
    target pg_proc%ROWTYPE;
    src text;
    digest text;
BEGIN
    IF current_setting('sr.guard_transaction',true) IS DISTINCT FROM 'on'
       OR mode NOT IN ('install','restore')
       OR current_user<>session_user OR current_setting('server_version_num')::int/10000<>17
       OR NOT ((current_database()='postgres' AND current_user='postgres'
               AND (SELECT count(*) FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault','pgcrypto'))=4)
            OR (current_database()='offline_trial' AND current_user='sr_trial_admin'
                AND NOT EXISTS (SELECT FROM pg_extension WHERE extname IN ('pg_cron','pg_net','supabase_vault'))))
       OR NOT pg_try_advisory_xact_lock(226,254)
       OR NOT EXISTS (SELECT FROM pg_namespace WHERE nspname='sr_cloud_clock' AND nspowner=current_user::regrole)
    THEN RAISE EXCEPTION 'unexpected renewal upgrade target'; END IF;
    PERFORM 1 FROM sr_cloud_clock.status WHERE id=1 FOR UPDATE;
    IF NOT FOUND THEN RAISE EXCEPTION 'missing clock'; END IF;
    SELECT * INTO STRICT target FROM pg_proc WHERE oid='sr_cloud_clock.renew()'::regprocedure;
    src := replace(target.prosrc,chr(13),'');
    digest := encode(sha256(convert_to(src,'UTF8')),'hex');
    IF target.proowner<>current_user::regrole OR target.prosecdef
       OR target.proconfig IS DISTINCT FROM ARRAY['search_path=pg_catalog']
       OR target.prolang<>(SELECT oid FROM pg_language WHERE lanname='plpgsql')
       OR EXISTS (SELECT FROM aclexplode(coalesce(target.proacl,acldefault('f',target.proowner))) a
                  WHERE a.grantee<>target.proowner)
       OR digest<>(CASE WHEN mode='restore' THEN guarded ELSE original END)
    THEN RAISE EXCEPTION 'unexpected renewal version or privileges'; END IF;
    -- Preserve the existing expiry check immediately after the bounded wait.
    src := CASE WHEN mode='restore' THEN replace(src,addition||marker,marker)
                ELSE replace(src,marker,addition||marker) END;
    IF encode(sha256(convert_to(src,'UTF8')),'hex')<>(CASE WHEN mode='restore' THEN original ELSE guarded END)
    THEN RAISE EXCEPTION 'unexpected replacement body'; END IF;
    EXECUTE format('CREATE OR REPLACE FUNCTION sr_cloud_clock.renew() RETURNS void
        LANGUAGE plpgsql SECURITY INVOKER SET search_path=pg_catalog AS %L',src);
    IF NOT EXISTS (SELECT FROM pg_proc WHERE oid=target.oid AND proowner=target.proowner
                   AND proacl IS NOT DISTINCT FROM target.proacl AND NOT prosecdef
                   AND proconfig=target.proconfig AND prosrc=src)
    THEN RAISE EXCEPTION 'renewal upgrade postcondition'; END IF;
END
$upgrade$;
