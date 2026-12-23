\set ON_ERROR_STOP on
-- psql 17. Read-only, no app objects required. Check again as the actual subscriber owner.
-- Unknown client types must block readiness just as they do in b_fenced().
WITH sessions AS (
    SELECT count(*) FILTER (WHERE backend_type='client backend') AS clients,
           count(*) FILTER (WHERE backend_type IS NULL) AS hidden,
           (SELECT count(*) FROM pg_catalog.pg_prepared_xacts
             WHERE database=current_database()) AS prepared
    FROM pg_catalog.pg_stat_activity
    WHERE datname=current_database() AND pid<>pg_backend_pid()
), policy AS (
    SELECT current_setting('log_statement',true) AS statements,
           current_setting('log_min_error_statement',true) AS errors,
           current_setting('log_min_duration_statement',true) AS slow,
           current_setting('log_min_duration_sample',true) AS sample,
           current_setting('log_transaction_sample_rate',true) AS tx_sample
)
SELECT current_setting('server_version_num')::int / 10000 = 17 AS pg17,
       to_regnamespace('shareroom_pilot') IS NOT NULL AS app_schema,
       clients, hidden, prepared, clients=0 AND hidden=0 AND prepared=0 AS session_clear,
       coalesce(statements,'unknown') AS log_statement,
       coalesce(errors,'unknown') AS log_min_error_statement,
       (statements='none' AND errors='panic' AND slow='-1' AND sample='-1'
        AND tx_sample::numeric=0
        AND current_setting('debug_print_parse',true)='off'
        AND current_setting('debug_print_rewritten',true)='off'
        AND current_setting('debug_print_plan',true)='off') IS TRUE AS core_log_safe
FROM sessions CROSS JOIN policy
\gset sr_probe_
\if :{?sr_preconnect_only}
\else
SELECT jsonb_build_object(
    'pg17', :'sr_probe_pg17'::boolean, 'app_schema', :'sr_probe_app_schema'::boolean,
    'clients', :'sr_probe_clients'::int, 'hidden', :'sr_probe_hidden'::int,
    'prepared', :'sr_probe_prepared'::int, 'session_clear', :'sr_probe_session_clear'::boolean,
    'log_statement', :'sr_probe_log_statement', 'log_min_error_statement', :'sr_probe_log_min_error_statement',
    'core_log_safe', :'sr_probe_core_log_safe'::boolean,
    'external_review_required', true);
\endif
