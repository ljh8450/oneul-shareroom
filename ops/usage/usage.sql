WITH edge AS (
  SELECT (statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date AS until_day
), calendar AS (
  SELECT until_day - n AS usage_day FROM edge CROSS JOIN generate_series(1,7) n
), agg AS (
  SELECT usage_day, count(id) AS attempts, count(id) FILTER (WHERE succeeded IS NULL) AS unknown_outcome,
         count(id) FILTER (WHERE operation='GENERATION') AS generations,
         count(id) FILTER (WHERE operation='TRANSCRIPTION') AS transcriptions,
         count(id) FILTER (WHERE (operation='GENERATION' AND (input_tokens IS NULL OR output_tokens IS NULL))
                             OR (operation='TRANSCRIPTION' AND audio_seconds IS NULL)) AS incomplete,
         sum(input_tokens) AS tokens_in, sum(output_tokens) AS tokens_out, sum(audio_seconds) AS seconds
  FROM calendar LEFT JOIN shareroom_pilot.ai_call_attempts USING(usage_day) GROUP BY usage_day
)
SELECT agg.*, coalesce(d.calls,0) AS ledger_calls,
       (SELECT coalesce(sum(f.calls),0) FROM shareroom_pilot.ai_api_features f
        WHERE f.usage_day=agg.usage_day) AS feature_calls
FROM agg LEFT JOIN shareroom_pilot.ai_api_days d USING(usage_day) ORDER BY usage_day;
