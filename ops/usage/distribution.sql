WITH edge AS (
  SELECT (statement_timestamp() AT TIME ZONE 'Asia/Seoul')::date AS until_day
), bounds AS (
  SELECT until_day, (until_day - 7)::timestamp AT TIME ZONE 'Asia/Seoul' AS lo,
         until_day::timestamp AT TIME ZONE 'Asia/Seoul' AS hi FROM edge
), writes AS (
  SELECT actor_id, operation, (result_resource_ids->>0)::uuid AS resource,
         date_trunc('minute',created_at AT TIME ZONE 'Asia/Seoul') AS slot
  FROM shareroom_pilot.write_requests CROSS JOIN bounds
  WHERE created_at >= lo AND created_at < hi
    AND operation IN ('startAiJob','retryAiJob','uploadFile','replaceFileVersion',
                      'postTeamChat','postFriendChat','postMeetingChat')
), stored AS (
  SELECT actor_id, slot, f.size AS bytes FROM writes w
    JOIN shareroom_pilot.file_assets f ON f.id=w.resource
    WHERE operation IN ('uploadFile','replaceFileVersion')
  UNION ALL SELECT actor_id,slot,a.byte_count FROM writes w
    JOIN shareroom_pilot.chat_attachments a ON a.team_message_id=w.resource WHERE operation='postTeamChat'
  UNION ALL SELECT actor_id,slot,a.byte_count FROM writes w
    JOIN shareroom_pilot.chat_attachments a ON a.friend_message_id=w.resource WHERE operation='postFriendChat'
  UNION ALL SELECT actor_id,slot,a.byte_count FROM writes w
    JOIN shareroom_pilot.chat_attachments a ON a.meeting_message_id=w.resource WHERE operation='postMeetingChat'
), samples(metric,day,value) AS (
  SELECT 'ai_account_day',slot::date,count(*) FROM writes
    WHERE operation IN ('startAiJob','retryAiJob') GROUP BY actor_id,slot::date
  UNION ALL SELECT 'chat_account_minute',slot::date,count(*) FROM writes
    WHERE operation IN ('postTeamChat','postFriendChat','postMeetingChat') GROUP BY actor_id,slot
  UNION ALL SELECT 'file_account_minute_bytes',slot::date,sum(bytes) FROM stored GROUP BY actor_id,slot
  UNION ALL SELECT 'inbox_latest_recipient_minute',minute::date,count(*) FROM (
    SELECT account_id,date_trunc('minute',happened_at AT TIME ZONE 'Asia/Seoul') AS minute
    FROM shareroom_pilot.interaction_inbox CROSS JOIN bounds
    WHERE happened_at >= lo AND happened_at < hi AND kind IN ('FRIEND','TEAM','MEETING')
  ) i GROUP BY account_id,minute
), calendar AS (
  SELECT metric, until_day - n AS day FROM bounds CROSS JOIN generate_series(1,7) n
    CROSS JOIN (VALUES ('ai_account_day'),('chat_account_minute'),('file_account_minute_bytes'),
                       ('inbox_latest_recipient_minute')) m(metric)
)
SELECT metric, day, count(value) AS samples, coalesce(sum(value),0) AS volume,
       percentile_disc(0.50) WITHIN GROUP (ORDER BY value) AS p50,
       percentile_disc(0.95) WITHIN GROUP (ORDER BY value) AS p95, max(value) AS peak
FROM calendar LEFT JOIN samples USING(metric,day) GROUP BY metric,day ORDER BY metric,day;
