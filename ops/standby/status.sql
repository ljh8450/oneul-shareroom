-- B. "current" describes the heartbeat only. Independently check A's publication_exact and reconcile data.
WITH config AS (
   SELECT oid, subenabled, subslotname, subpublications FROM pg_subscription
   WHERE subname='sr_v48_sub' AND subdbid=(SELECT oid FROM pg_database WHERE datname=current_database())
), expected AS (
   SELECT to_regclass(format('shareroom_pilot.%I',name))::oid AS id FROM sr_guard.layout
   UNION ALL SELECT 'sr_guard.pulse'::regclass::oid
), report AS (
   SELECT true AS heartbeat_only, sr_guard.b_fenced() AS b_fenced,
          (SELECT count(*) FROM expected) AS planned,
          (SELECT count(*) FROM pg_subscription_rel WHERE srsubid=(SELECT oid FROM config)) AS total,
          (SELECT count(*) FROM pg_subscription_rel s JOIN expected e ON e.id=s.srrelid
             WHERE s.srsubid=(SELECT oid FROM config) AND s.srsubstate='r') AS ready,
          EXISTS (SELECT FROM config WHERE subenabled AND subslotname='sr_v48_slot'
                  AND subpublications=ARRAY['sr_v48_pub']::text[]) AS configured,
          EXISTS (SELECT FROM pg_stat_subscription WHERE subid=(SELECT oid FROM config)
                  AND worker_type='apply' AND pid IS NOT NULL) AS worker,
          (SELECT apply_error_count+sync_error_count FROM pg_stat_subscription_stats WHERE subid=(SELECT oid FROM config)) AS errors,
          (SELECT ceil(extract(epoch FROM clock_timestamp()-sampled_at)*1000)::bigint FROM sr_guard.pulse) AS age_ms
)
SELECT to_jsonb(report) || jsonb_build_object('state',
 CASE WHEN planned<>117 OR total<>117 OR ready<>117 OR NOT configured OR NOT worker
           OR b_fenced IS NOT TRUE OR age_ms IS NULL OR age_ms<0 OR errors IS DISTINCT FROM 0 THEN 'unverified'
      WHEN age_ms>300000 THEN 'overdue'
      WHEN age_ms>=240000 THEN 'critical'
      WHEN age_ms>=180000 THEN 'alert'
      WHEN age_ms>=120000 THEN 'warning'
      WHEN age_ms>60000 THEN 'delayed'
      ELSE 'current' END)
FROM report;
