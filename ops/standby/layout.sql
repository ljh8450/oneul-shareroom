-- psql include. Called in a transaction on both A and B. This is intentionally one-shot.
SET LOCAL search_path = pg_catalog;
SET LOCAL lock_timeout='3s';
SET LOCAL statement_timeout='20s';
CREATE SCHEMA sr_guard;
REVOKE ALL ON SCHEMA sr_guard FROM PUBLIC;
CREATE TABLE sr_guard.pulse (
    singleton boolean PRIMARY KEY CHECK (singleton),
    tick bigint NOT NULL,
    sampled_at timestamptz NOT NULL,
    sequences jsonb NOT NULL
);
CREATE TABLE sr_guard.layout (name name PRIMARY KEY);
REVOKE ALL ON ALL TABLES IN SCHEMA sr_guard FROM PUBLIC;
INSERT INTO sr_guard.layout SELECT unnest(ARRAY[
    'account_deletion_ledger', 'accounts', 'ai_api_days', 'ai_api_features',
    'ai_applications', 'ai_applied_changes', 'ai_call_attempts', 'ai_jobs',
    'ai_team_roster_epochs', 'ai_usage_readers', 'api_traffic_totals', 'billing_environment',
    'billing_events', 'billing_orders', 'calendar_connections', 'calendar_consent',
    'calendar_items', 'chat_attachments', 'cheer_links', 'data_export_revocations',
    'data_request_events', 'data_requests', 'delivery_status_events', 'feedback_transfer_sources',
    'feedback_transfers', 'file_assets', 'friend_chat_messages', 'friend_invitations',
    'friendships', 'incident_actions', 'incident_delivery_alerts', 'incident_monitor_events',
    'incident_operators', 'incident_relay_gate', 'incident_ticket_links', 'incidents',
    'interaction_inbox', 'interaction_push', 'invitations', 'leader_review_requests',
    'materials', 'meeting_attendance', 'meeting_attendance_versions', 'meeting_availability',
    'meeting_chat_messages', 'meeting_document_drafts', 'meeting_document_sources', 'meeting_document_versions',
    'meeting_events', 'meeting_failure_references', 'meeting_feedback', 'meeting_file_versions',
    'meeting_followup_agenda', 'meeting_materials', 'meeting_minutes_drafts', 'meeting_notice_message_sources',
    'meeting_schedule_events', 'meeting_template_versions', 'meetings', 'memberships',
    'minutes_publications', 'native_devices', 'notice_delivery_attempts', 'notice_dispatches',
    'notice_recipients', 'notice_targets', 'operator_audit_events', 'operator_roles',
    'personal_events', 'personal_reminder_deliveries', 'personal_reminders', 'personal_task_shares',
    'personal_tasks', 'preparations', 'presentation_states', 'push_subscriptions',
    'recording_consents', 'reflection_moves', 'reflections', 'reminder_jobs',
    'reminder_preferences', 'routine_days', 'routine_defaults', 'routine_entries',
    'routine_snapshots', 'routine_templates', 'service_active_days', 'service_active_totals',
    'service_channel_days', 'service_channel_visitors', 'service_entries', 'service_measurement',
    'service_retention_totals', 'service_role_changes', 'service_signup_channels', 'service_signup_days',
    'spring_session', 'spring_session_attributes', 'support_replies', 'support_tickets',
    'team_audit_events', 'team_chat_messages', 'team_cheer_reactions', 'team_cheers',
    'team_entitlement_changes', 'team_entitlements', 'team_goals', 'team_notice_choices',
    'team_notice_events', 'team_notice_policies', 'team_notice_publications', 'team_templates',
    'team_usage_events', 'teams', 'template_versions', 'write_requests'
]::name[]);
DO $$
BEGIN
    IF current_setting('server_version_num')::int / 10000 <> 17
       OR (SELECT count(*) FROM sr_guard.layout) <> 116
       OR EXISTS (
          SELECT 1 FROM sr_guard.layout l FULL JOIN
            (SELECT * FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace
             AND relkind IN ('r','p') AND relpersistence='p' AND relname <> 'flyway_schema_history') t
          ON l.name=t.relname
          WHERE t.oid IS NULL OR l.name IS NULL OR t.relkind <> 'r' OR t.relreplident <> 'd'
             OR t.relrowsecurity OR NOT EXISTS (SELECT FROM pg_index i WHERE i.indrelid=t.oid
                 AND i.indisprimary AND i.indisvalid AND i.indimmediate)
       )
       OR EXISTS (SELECT FROM pg_trigger g JOIN pg_class t ON t.oid=g.tgrelid
                    WHERE t.relnamespace='shareroom_pilot'::regnamespace AND NOT g.tgisinternal AND g.tgenabled <> 'O')
       OR (SELECT count(*) FROM pg_class WHERE relnamespace='shareroom_pilot'::regnamespace AND relkind='S' AND relpersistence='p') <> 13
       OR EXISTS (SELECT FROM pg_stat_subscription WHERE subname='sr_v48_sub')
    THEN RAISE EXCEPTION 'Expected clean V48 application layout'; END IF;
END $$;
