-- Single read-only query on B. Run after the current tick has committed.
-- "ok" concerns observed server copies only. It says nothing about application
-- recovery, deleted user data, PC power state or delivery to an alert receiver.
WITH clock AS (
    SELECT statement_timestamp() AS seen
), bounds AS (
    SELECT seen, date_trunc('minute',seen,'UTC') AS stop_at FROM clock
), ticks AS (
    -- A sample reports the preceding request and commit. Include the current
    -- minute as a separate witness to the final completed minute's dispatch.
    SELECT m.*, m.checked_at<b.stop_at AS closed,
           lag(m.runs) OVER w AS prev_run, lag(m.snapshot) OVER w AS prev_source,
           greatest(m.age_ms,m.prior_age_ms) AS worst,
           (m.last_http IS DISTINCT FROM 204 OR m.timed_out IS DISTINCT FROM false
            OR m.outcome<>'queued' OR m.consecutive<>0) AS bad,
           (m.level='missing' OR m.snapshot IS NULL OR NOT isfinite(m.snapshot)
            OR m.level<>CASE WHEN m.checked_at-m.snapshot>interval '300 seconds' THEN 'breach'
                             WHEN m.checked_at-m.snapshot>=interval '240 seconds' THEN 'urgent'
                             WHEN m.checked_at-m.snapshot>=interval '120 seconds' THEN 'warning'
                             ELSE 'ok' END
            OR m.request_id IS NULL OR m.runs<=0 OR m.age_ms IS NULL OR m.age_ms<0
            OR m.prior_age_ms IS NULL OR m.prior_age_ms<0
            OR m.age_ms IS DISTINCT FROM ceil(extract(epoch FROM m.checked_at-m.snapshot)*1000)
            OR m.minute_slot<>(floor(extract(epoch FROM m.checked_at)/60)::bigint % 4320)
           ) AS unknown
    FROM sr_cloud_clock.samples m CROSS JOIN bounds b
    WHERE m.checked_at>=b.stop_at-interval '24 hours' AND m.checked_at<=b.seen
    WINDOW w AS (ORDER BY m.checked_at,m.minute_slot)
), history AS (
    SELECT count(*) AS n, 1440-count(DISTINCT date_trunc('minute',checked_at,'UTC')) AS missing,
           count(*) FILTER (WHERE bad) AS bad, count(*) FILTER (WHERE unknown) AS unknown,
           max(worst) AS maximum_ms,
           count(*) FILTER (WHERE worst>=120000) AS warnings,
           count(*) FILTER (WHERE worst>=240000) AS urgent,
           count(*) FILTER (WHERE worst>300000) AS breaches,
           min(runs) AS first_run,max(runs) AS last_run
    FROM ticks WHERE closed
), continuity AS (
    SELECT count(*) FILTER (WHERE prev_run IS NOT NULL
           AND (runs::numeric<>prev_run::numeric+1 OR snapshot<=prev_source)) AS jumps,
           count(*)-count(DISTINCT request_id) AS missing_or_duplicate_ids,
           count(*) FILTER (WHERE NOT closed) AS tails
    FROM ticks
), tail AS (
    SELECT * FROM ticks WHERE NOT closed ORDER BY checked_at DESC LIMIT 1
), current_state AS (
    SELECT b.*, c.windows, s.runs, s.failures, c.failures AS dispatch_errors,
           s.budget::numeric-s.used AS remaining,
           ceil(extract(epoch FROM b.seen-s.snapshot)*1000) AS age_ms,
           greatest(t.worst, s.prior_age_ms,ceil(extract(epoch FROM b.seen-s.snapshot)*1000)) AS tail_max_ms,
           (c.windows>0 AND c.daily_bytes=33554432 AND isfinite(c.renew_at)
            AND c.renew_at=s.expires AND s.expires>b.seen
            AND s.last_ok>=s.expires-interval '24 hours') IS TRUE AS renewed,
           (s.active AND NOT c.stopped AND c.outcome='queued' AND s.reason='ok'
            AND s.failures=0 AND s.used>=0 AND s.budget::numeric-s.used>=16384
            AND s.expires>b.seen AND isfinite(s.expires)
            AND (c.failures=0 OR c.last_failure<b.stop_at-interval '24 hours')
            AND EXISTS (SELECT FROM cron.job j WHERE j.jobid=c.job_id AND j.active
                        AND j.jobname='oneul-cloud-tick' AND j.database=current_database()
                        AND j.username=current_user AND j.schedule='* * * * *'
                        AND j.command='SELECT sr_cloud_clock.dispatch()')) IS TRUE AS active,
           (NOT t.unknown AND NOT t.bad AND t.runs::numeric+1=s.runs
            AND NOT EXISTS (SELECT FROM sr_cloud_clock.samples WHERE checked_at>b.seen)
            AND c.request_id<>t.request_id AND c.queued_at>=b.stop_at
            AND c.queued_at<=t.checked_at AND c.last_tick BETWEEN t.checked_at AND b.seen
            AND s.last_ok BETWEEN c.queued_at AND b.seen
            AND s.snapshot>t.snapshot AND s.snapshot<=b.seen
            AND s.prior_age_ms>=0) IS TRUE AS tail_ok
    FROM bounds b
    LEFT JOIN sr_cloud.state s ON s.id=1
    LEFT JOIN sr_cloud_clock.status c ON c.id=1
    LEFT JOIN tail t ON true
)
SELECT jsonb_build_object(
    'verdict', CASE WHEN h.breaches>0 OR c.tail_max_ms>300000 THEN 'breach'
                    WHEN h.n<>1440 OR h.missing<>0 OR h.unknown<>0 OR a.tails<>1
                      OR a.missing_or_duplicate_ids<>0 OR NOT c.tail_ok THEN 'unconfirmed'
                    WHEN h.bad<>0 OR a.jumps<>0 OR NOT c.active OR NOT c.renewed
                      OR greatest(h.maximum_ms,c.tail_max_ms)>=120000 THEN 'review'
                    ELSE 'ok' END,
    'endUtc',to_char(c.stop_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI"Z"'),
    'minutes',h.n,'missing',h.missing,'unknown',h.unknown,'bad',h.bad,
    'jumps',a.jumps,'missingOrDuplicateRequests',a.missing_or_duplicate_ids,
    'maxMs',h.maximum_ms,'ge120s',h.warnings,'ge240s',h.urgent,'gt300s',h.breaches,
    'firstRun',h.first_run,'lastRun',h.last_run,'tailOk',c.tail_ok,'tailMaxMs',c.tail_max_ms,
    'ageMs',c.age_ms,'runs',c.runs,'failed',c.failures,'dispatchErrors',c.dispatch_errors,
    'active',c.active,'renewals',c.windows,'renewed',c.renewed,'bytesLeft',c.remaining
) AS audit
FROM history h CROSS JOIN continuity a CROSS JOIN current_state c;
