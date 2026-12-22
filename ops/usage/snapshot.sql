SELECT statement_timestamp() AS sampled_at,
  (SELECT count(*) FROM shareroom_pilot.ai_jobs WHERE status='PENDING') AS queued,
  (SELECT count(*) FROM shareroom_pilot.ai_jobs WHERE status='RUNNING') AS running,
  (SELECT count(*) FROM shareroom_pilot.active_meeting_media_peers) AS active_connections,
  (SELECT count(*) FROM shareroom_pilot.interaction_push WHERE pending) AS pending_device_rows,
  (SELECT count(*) FROM shareroom_pilot.push_subscriptions WHERE revoked_at IS NULL) AS registered_devices;
