CREATE TABLE calendar_consent (
    owner_id uuid PRIMARY KEY REFERENCES accounts,
    state uuid NOT NULL UNIQUE,
    session_hash bytea NOT NULL,
    verifier text NOT NULL,
    expires_at timestamptz NOT NULL
);
CREATE TABLE calendar_connections (
    id uuid PRIMARY KEY,
    owner_id uuid UNIQUE NOT NULL REFERENCES accounts,
    credential bytea NOT NULL,
    status text NOT NULL CHECK (status IN ('CONNECTED','ERROR')),
    last_synced_at timestamptz
);
CREATE TABLE calendar_items (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    connection_id uuid NOT NULL REFERENCES calendar_connections ON DELETE CASCADE,
    external_id text NOT NULL,
    sync_tag uuid NOT NULL,
    title text NOT NULL,
    starts_at timestamptz NOT NULL,
    ends_at timestamptz NOT NULL,
    all_day boolean NOT NULL,
    UNIQUE(connection_id, external_id)
);
CREATE INDEX calendar_items_day ON calendar_items(connection_id,starts_at,ends_at);

ALTER TABLE routine_entries ADD COLUMN starts_local_time time;
UPDATE routine_entries e SET starts_local_time = (i->>'startsLocalTime')::time
FROM routine_templates t CROSS JOIN LATERAL jsonb_array_elements(t.items) i
WHERE e.template_id=t.id AND e.routine_item_id=(i->>'id')::uuid;

CREATE VIEW personal_reminder_targets AS
SELECT e.owner_id, 'PERSONAL_EVENT'::text AS target_type, e.id AS target_id, e.title, e.starts_at AS anchor
FROM personal_events e
UNION ALL
SELECT t.owner_id, 'TASK', t.id, t.title, COALESCE(t.due_at, p.anchor)
FROM personal_tasks t LEFT JOIN (
    SELECT p.id, mem.account_id, CASE WHEN p.due_kind='FIXED' THEN p.fixed_due_at ELSE m.starts_at END AS anchor
    FROM preparations p JOIN visible_team_meetings m ON (m.team_id,m.id)=(p.team_id,p.meeting_id)
    JOIN memberships mem ON mem.team_id=p.team_id AND mem.revoked_at IS NULL
    WHERE p.revoked_at IS NULL AND m.status <> 'CANCELED'
) p ON (p.id,p.account_id)=(t.preparation_id,t.owner_id)
WHERE t.deleted_at IS NULL AND t.completed_at IS NULL AND COALESCE(t.due_at,p.anchor) IS NOT NULL
UNION ALL
SELECT e.owner_id, 'ROUTINE_ENTRY', e.id, e.title, (e.routine_date + e.starts_local_time) AT TIME ZONE 'Asia/Seoul'
FROM routine_entries e JOIN routine_days d USING(owner_id,routine_date,template_id)
WHERE e.status='PENDING' AND e.starts_local_time IS NOT NULL;

CREATE TABLE personal_reminders (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    owner_id uuid NOT NULL REFERENCES accounts,
    target_type text NOT NULL CHECK (target_type IN ('TASK','PERSONAL_EVENT','ROUTINE_ENTRY')),
    target_id uuid NOT NULL,
    enabled boolean NOT NULL,
    lead interval NOT NULL,
    UNIQUE(owner_id,target_type,target_id)
);
CREATE TABLE personal_reminder_deliveries (
    reminder_id uuid NOT NULL REFERENCES personal_reminders ON DELETE CASCADE,
    subscription_id uuid NOT NULL REFERENCES push_subscriptions ON DELETE CASCADE,
    due_at timestamptz NOT NULL,
    outcome text NOT NULL,
    retry_at timestamptz,
    PRIMARY KEY(reminder_id,subscription_id,due_at)
);
CREATE VIEW personal_reminder_schedule AS
SELECT r.*, t.title, t.anchor, t.anchor-r.lead AS remind_at
FROM personal_reminders r JOIN personal_reminder_targets t USING(owner_id,target_type,target_id);

CREATE FUNCTION cancel_item_reminder() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM personal_reminders WHERE target_id=OLD.id AND owner_id=OLD.owner_id AND target_type=TG_ARGV[0];
    RETURN NULL;
END $$;
CREATE TRIGGER cancel_finished_task AFTER UPDATE ON personal_tasks FOR EACH ROW
    WHEN (NEW.completed_at IS NOT NULL OR NEW.deleted_at IS NOT NULL OR (OLD.due_at IS NOT NULL AND NEW.due_at IS NULL))
    EXECUTE FUNCTION cancel_item_reminder('TASK');
CREATE TRIGGER cancel_finished_routine AFTER UPDATE ON routine_entries FOR EACH ROW
    WHEN (NEW.status<>'PENDING') EXECUTE FUNCTION cancel_item_reminder('ROUTINE_ENTRY');
CREATE TRIGGER cancel_deleted_event AFTER DELETE ON personal_events FOR EACH ROW EXECUTE FUNCTION cancel_item_reminder('PERSONAL_EVENT');

CREATE TABLE native_devices (
    id uuid PRIMARY KEY,
    owner_id uuid NOT NULL REFERENCES accounts,
    subscription_id uuid UNIQUE NOT NULL REFERENCES push_subscriptions ON DELETE CASCADE
);
CREATE FUNCTION erase_connected_planner_data() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM native_devices WHERE owner_id=NEW.id;
    DELETE FROM calendar_consent WHERE owner_id=NEW.id;
    DELETE FROM calendar_connections WHERE owner_id=NEW.id;
    DELETE FROM personal_reminders WHERE owner_id=NEW.id;
    RETURN NULL;
END $$;
CREATE TRIGGER erase_connected_planner AFTER UPDATE OF deleted_at ON accounts FOR EACH ROW
    WHEN (NEW.deleted_at IS NOT NULL) EXECUTE FUNCTION erase_connected_planner_data();
CREATE TRIGGER active_calendar_consent BEFORE INSERT OR UPDATE ON calendar_consent FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_calendar_connection BEFORE INSERT OR UPDATE ON calendar_connections FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
CREATE TRIGGER active_reminder_owner BEFORE INSERT OR UPDATE ON personal_reminders FOR EACH ROW EXECUTE FUNCTION enforce_active_data_owner('owner_id');
