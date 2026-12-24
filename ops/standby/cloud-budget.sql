-- B only. One read-only point of internal accounting, not provider egress.
-- Run after this minute's worker commits or a planned wait. Only compare complete points from
-- the same window. No historical balances are available in the samples ring.
WITH clock AS (
    SELECT statement_timestamp() AS seen
), bounds AS (
    SELECT seen,date_trunc('minute',seen,'UTC') AS minute_at FROM clock
), point AS (
    SELECT b.*, c.windows,c.daily_bytes,s.expires,s.budget,s.used,s.runs,
           s.budget::numeric-s.used AS remaining,
           (s.active AND NOT c.stopped AND s.failures BETWEEN 0 AND 4
             AND EXISTS (SELECT FROM cron.job j WHERE j.jobid=c.job_id AND j.active
                   AND j.database=current_database() AND j.username=current_user
                   AND j.jobname='oneul-cloud-tick' AND j.schedule='* * * * *'
                   AND j.command='SELECT sr_cloud_clock.dispatch()')) IS TRUE AS running,
           (c.outcome='budget' OR s.reason='budget') IS TRUE AS held,
           (c.windows>=0 AND c.daily_bytes=33554432 AND s.expires=c.renew_at
             AND isfinite(s.expires) AND s.expires>b.seen
             AND s.expires<=b.seen+interval '24 hours'
             AND s.used BETWEEN 0 AND s.budget AND s.runs>0
             AND s.budget::numeric-s.used<=CASE WHEN c.windows=0 THEN 67108864
                                               ELSE c.daily_bytes END) IS TRUE AS policy_ok,
           (c.windows>0 AND s.last_ok BETWEEN s.expires-interval '24 hours' AND b.seen)
               IS TRUE AS after_renewal,
           -- The sample precedes dispatch commit. A planned wait keeps the
           -- preceding real request, nonce, snapshot and successful response.
           (m.n=1 AND c.last_tick BETWEEN m.observed AND b.seen AND c.request_id IS NOT NULL
             AND s.last_nonce=floor(extract(epoch FROM c.queued_at))
             AND s.failures=0 AND s.reason='ok' AND s.last_ok BETWEEN c.queued_at AND b.seen
             AND s.snapshot BETWEEN c.queued_at-interval '5 seconds' AND b.seen) IS TRUE AS settled,
           (c.outcome='queued' AND m.outcome='queued'
             AND c.queued_at BETWEEN b.minute_at AND m.observed
             AND c.request_id IS DISTINCT FROM m.request_id
             AND s.runs::numeric=m.prev_run::numeric+1 AND s.snapshot>m.prev_snapshot) IS TRUE AS sent,
           (c.outcome='paced' AND m.outcome='paced' AND c.request_id=m.request_id
             AND c.queued_at>=b.minute_at-interval '2 minutes' AND c.queued_at<b.minute_at
             AND s.last_ok<=m.observed AND m.last_http=204 AND m.no_timeout AND m.consecutive=0
             AND s.runs=m.prev_run AND s.snapshot=m.prev_snapshot
             -- Age is evaluated when deciding to wait, not when the operator
             -- reads this query. Allow up to 5 seconds to write the sample.
             AND m.observed-s.snapshot BETWEEN interval '0 seconds' AND interval '155 seconds'
             AND b.seen-s.snapshot<interval '210 seconds'
             AND m.age_ms=ceil(extract(epoch FROM m.observed-s.snapshot)*1000)) IS TRUE AS paced
    FROM bounds b
    LEFT JOIN sr_cloud.state s ON s.id=1
    LEFT JOIN sr_cloud_clock.status c ON c.id=1
    CROSS JOIN LATERAL (
        SELECT count(*) AS n,max(checked_at) AS observed,max(runs) AS prev_run,
               max(snapshot) AS prev_snapshot,max(outcome) AS outcome,max(request_id) AS request_id,
               max(last_http) AS last_http,bool_and(timed_out IS FALSE) AS no_timeout,
               max(consecutive) AS consecutive,max(age_ms) AS age_ms
        FROM sr_cloud_clock.samples WHERE checked_at>=b.minute_at AND checked_at<=b.seen
    ) m
), verified AS (
    SELECT *,settled AND (sent OR paced) AS complete,settled AND paced AS tail_paced FROM point
), slots AS (
    -- Count future UTC minute boundaries strictly before expiry. An exact
    -- boundary belongs to renewal. The current minute has already settled.
    SELECT p.*, running AND policy_ok AS ready,
           CASE WHEN running AND policy_ok AND complete AND (windows=0 OR after_renewal) THEN
                greatest(0,ceil(extract(epoch FROM expires)/60)
                           -floor(extract(epoch FROM seen)/60)-1)::integer END AS n
    FROM verified p
), estimate AS (
    -- Separate stress scenario. Budget one 60 KiB write in each started
    -- three-minute block, then retain an additional full AI reservation.
    SELECT *,remaining-n*16384 AS margin,(n+2)/3 AS paced_writes FROM slots
), projection AS (
    SELECT *,paced_writes*61440 AS paced_bytes,
           CASE WHEN n>0 THEN remaining-paced_writes*61440-1163264 END AS paced_margin
    FROM estimate
)
SELECT jsonb_build_object(
    'observedUtc',to_char(seen AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'minuteUtc',to_char(minute_at AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"'),
    'expiresUtc',CASE WHEN isfinite(expires) THEN
                     to_char(expires AT TIME ZONE 'UTC','YYYY-MM-DD"T"HH24:MI:SS.US"Z"') END,
    'windows',windows,'dailyBytes',daily_bytes,'budget',budget,'used',used,
    'runs',runs,'bytesLeft',remaining,'complete',complete,'tailPaced',tail_paced,
    'renewalReady',ready,'renewed',ready AND after_renewal,
    'ticksLeft',n,'baseBytes',n*16384,'baseMargin',margin,
    -- Replace one base tick with a maximum regular or AI reservation.
    'oneNormalMargin',CASE WHEN n>0 THEN margin-(376832-16384) END,
    'oneAiMargin',CASE WHEN n>0 THEN margin-(1163264-16384) END,
    'pacedWrites',paced_writes,'pacedBytes',paced_bytes,
    'pacedAiMargin',paced_margin,'pacedAiCovered',paced_margin>=0,
    'verdict',CASE WHEN windows IS NULL OR expires IS NULL THEN 'unconfirmed'
                   WHEN expires<=seen THEN 'expired'
                   WHEN NOT running THEN 'paused'
                   WHEN NOT policy_ok THEN 'policy'
                   WHEN held THEN 'held'
                   WHEN n IS NULL THEN 'unconfirmed'
                   WHEN n=0 THEN 'due'
                   WHEN margin<0 THEN 'base-risk'
                   WHEN margin<376832-16384 THEN 'normal-risk'
                   WHEN margin<1163264-16384 THEN 'ai-risk'
                   ELSE 'covered' END
) AS budget_point FROM projection;
