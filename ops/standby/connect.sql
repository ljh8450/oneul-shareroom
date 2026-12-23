\set ON_ERROR_STOP on
\set ECHO none
-- psql on B via a secured direct session. Supply SR_SOURCE_HOST and SR_STREAM_PASSWORD via the local launcher.
-- Never run via a dashboard or put the password in psql command arguments.
\getenv source_host SR_SOURCE_HOST
SELECT (:'source_host' ~ '^db[.][a-z0-9]{20}[.]supabase[.]co$'
    AND sr_guard.b_fenced() IS TRUE
    AND NOT EXISTS (SELECT FROM pg_publication WHERE pubname='sr_v48_pub')
    AND NOT EXISTS (SELECT FROM pg_stat_subscription WHERE subname='sr_v48_sub')
    AND NOT EXISTS (SELECT FROM sr_guard.pulse)
    AND (SELECT count(*) FROM sr_guard.layout)=116
    AND NOT EXISTS (SELECT FROM shareroom_pilot.service_measurement)
    AND pg_has_role('pg_create_subscription','USAGE') AND has_database_privilege(current_database(),'CREATE')
    AND EXISTS (SELECT FROM pg_stat_ssl WHERE pid=pg_backend_pid() AND ssl)) AS eligible \gset
\if :eligible
\else
  \echo 'Refusing subscription. Check target, TLS, role and input.'
  SELECT 1/0;
\endif
-- Do not even import the password into psql variables until the final same-session check.
-- Server-side catalog access and external logging still require independent review.
\ir check-logs.sql
\getenv stream_password SR_STREAM_PASSWORD
\set stream 'host=' :source_host ' dbname=postgres user=sr_stream port=5432 sslmode=verify-full sslrootcert=system connect_timeout=10 password=' :stream_password
\unset stream_password
CREATE SUBSCRIPTION sr_v48_sub CONNECTION :'stream' PUBLICATION sr_v48_pub
    WITH (slot_name='sr_v48_slot', copy_data=true, disable_on_error=true, password_required=true);
\unset stream
