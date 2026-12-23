\set ON_ERROR_STOP on
-- Optional. Only the owner of sr_guard.beat() should schedule it. No external calls.
BEGIN;
SET LOCAL search_path=pg_catalog;
DO $$
BEGIN
    IF NOT EXISTS (SELECT FROM pg_extension WHERE extname='pg_cron') OR NOT EXISTS
       (SELECT FROM pg_proc WHERE oid='sr_guard.beat()'::regprocedure AND proowner=current_user::regrole)
    THEN RAISE EXCEPTION 'Owner and pg_cron required'; END IF;
    IF EXISTS (SELECT FROM cron.job WHERE jobname='sr_v48_pulse') THEN
        RAISE EXCEPTION 'Already scheduled'; END IF;
    PERFORM cron.schedule('sr_v48_pulse','* * * * *','select sr_guard.beat()');
END $$;
COMMIT;
