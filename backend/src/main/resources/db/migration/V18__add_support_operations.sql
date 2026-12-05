CREATE TABLE operator_roles (
    account_id UUID NOT NULL REFERENCES accounts (id),
    team_id UUID NOT NULL REFERENCES teams (id),
    granted_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMPTZ,
    PRIMARY KEY (account_id, team_id)
);

CREATE TABLE support_tickets (
    id UUID PRIMARY KEY,
    requester_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    team_id UUID NOT NULL,
    meeting_id UUID,
    category VARCHAR(12) NOT NULL CHECK (category IN ('PUSH_MISSING', 'SCHEDULE', 'ACCESS', 'OTHER')),
    title VARCHAR(120) NOT NULL,
    body VARCHAR(4000) NOT NULL,
    status VARCHAR(11) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'IN_PROGRESS', 'CLOSED')),
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (team_id, membership_id, requester_id) REFERENCES memberships (team_id, id, account_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);
CREATE INDEX support_tickets_owner_idx ON support_tickets (requester_id, created_at DESC, id DESC);
CREATE INDEX support_tickets_team_idx ON support_tickets (team_id, created_at DESC, id DESC);

CREATE TABLE support_replies (
    id UUID PRIMARY KEY,
    ticket_id UUID NOT NULL REFERENCES support_tickets (id),
    operator_id UUID NOT NULL REFERENCES accounts (id),
    body VARCHAR(4000) NOT NULL,
    replied_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX support_replies_ticket_idx ON support_replies (ticket_id, replied_at, id);

CREATE TABLE operator_audit_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    actor_id UUID NOT NULL REFERENCES accounts (id),
    ticket_id UUID REFERENCES support_tickets (id),
    run_id UUID,
    kind VARCHAR(24) NOT NULL CHECK (kind IN ('TICKET_VIEWED', 'TIMELINE_VIEWED', 'REPLIED', 'CLOSED',
        'DELIVERY_REQUEUED', 'REVIEW_REQUESTED', 'REVIEW_RESOLVED')),
    occurred_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX operator_audit_ticket_idx ON operator_audit_events (ticket_id, occurred_at DESC);
CREATE INDEX operator_audit_run_idx ON operator_audit_events (run_id, occurred_at DESC);

CREATE TABLE leader_review_requests (
    id UUID PRIMARY KEY,
    run_id UUID NOT NULL,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    requested_by UUID NOT NULL REFERENCES accounts (id),
    reason VARCHAR(22) NOT NULL CHECK (reason IN ('ATTENDANCE_UNCONFIRMED', 'SHARE_CONFIRMATION')),
    message VARCHAR(500) NOT NULL,
    status VARCHAR(8) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    created_at TIMESTAMPTZ NOT NULL,
    resolved_at TIMESTAMPTZ,
    resolved_by UUID REFERENCES accounts (id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    CHECK ((status = 'RESOLVED') = (resolved_at IS NOT NULL AND resolved_by IS NOT NULL))
);
CREATE UNIQUE INDEX leader_review_open_idx ON leader_review_requests (run_id, reason) WHERE status = 'OPEN';
CREATE INDEX leader_review_team_idx ON leader_review_requests (team_id, created_at DESC, id DESC);

CREATE TABLE meeting_schedule_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    schedule_revision INTEGER NOT NULL,
    status VARCHAR(11) NOT NULL,
    starts_at TIMESTAMPTZ,
    occurred_at TIMESTAMPTZ NOT NULL,
    imported BOOLEAN NOT NULL DEFAULT FALSE,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);
CREATE INDEX meeting_schedule_events_idx ON meeting_schedule_events (meeting_id, occurred_at DESC, id DESC);
INSERT INTO meeting_schedule_events (team_id, meeting_id, schedule_revision, status, starts_at, occurred_at, imported)
SELECT team_id, id, schedule_revision, status, starts_at, updated_at, TRUE FROM meetings;

CREATE FUNCTION capture_meeting_schedule_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' OR (OLD.starts_at, OLD.status, OLD.schedule_revision)
        IS DISTINCT FROM (NEW.starts_at, NEW.status, NEW.schedule_revision) THEN
        INSERT INTO meeting_schedule_events (team_id, meeting_id, schedule_revision, status, starts_at, occurred_at)
        VALUES (NEW.team_id, NEW.id, NEW.schedule_revision, NEW.status, NEW.starts_at, NEW.updated_at);
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER capture_meeting_schedule_event AFTER INSERT OR UPDATE ON meetings
    FOR EACH ROW EXECUTE FUNCTION capture_meeting_schedule_event();

ALTER TABLE notice_delivery_attempts ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0);
UPDATE notice_delivery_attempts SET attempt_count = 1 WHERE attempted_at IS NOT NULL;

CREATE TABLE delivery_status_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    delivery_id UUID NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(9) NOT NULL,
    attempt_count INTEGER NOT NULL,
    error_code VARCHAR(80),
    imported BOOLEAN NOT NULL DEFAULT FALSE
);
CREATE INDEX delivery_status_events_idx ON delivery_status_events (delivery_id, id DESC);
INSERT INTO delivery_status_events (delivery_id, occurred_at, status, attempt_count, error_code, imported)
SELECT id, COALESCE(provider_accepted_at, CURRENT_TIMESTAMP), status, attempt_count, last_error_code, TRUE FROM reminder_jobs
UNION ALL
SELECT id, COALESCE(finished_at, attempted_at, queued_at), status, attempt_count, error_code, TRUE FROM notice_delivery_attempts;

CREATE FUNCTION capture_delivery_status_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    error_code VARCHAR(80) := to_jsonb(NEW)->>TG_ARGV[0];
BEGIN
    IF TG_OP = 'INSERT' OR (OLD.status, OLD.attempt_count, to_jsonb(OLD)->>TG_ARGV[0])
        IS DISTINCT FROM (NEW.status, NEW.attempt_count, error_code) THEN
        INSERT INTO delivery_status_events (delivery_id, occurred_at, status, attempt_count, error_code)
        VALUES (NEW.id, clock_timestamp(), NEW.status, NEW.attempt_count, error_code);
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER capture_reminder_delivery AFTER INSERT OR UPDATE ON reminder_jobs
    FOR EACH ROW EXECUTE FUNCTION capture_delivery_status_event('last_error_code');
CREATE TRIGGER capture_notice_delivery AFTER INSERT OR UPDATE ON notice_delivery_attempts
    FOR EACH ROW EXECUTE FUNCTION capture_delivery_status_event('error_code');

CREATE VIEW support_deliveries AS
    SELECT j.id, p.team_id, j.meeting_id, j.account_id, 'MEETING_REMINDER'::text AS kind,
        j.status::text AS state, j.attempt_count, j.due_at, j.provider_accepted_at AS accepted_at,
        j.last_error_code AS error_code, s.revoked_at AS subscription_revoked_at, meeting.starts_at AS retry_until,
        (p.enabled AND m.revoked_at IS NULL AND s.revoked_at IS NULL AND meeting.status = 'SCHEDULED'
            AND meeting.schedule_revision = j.schedule_revision) AS eligible
    FROM reminder_jobs j JOIN reminder_preferences p ON p.id = j.preference_id
    JOIN meetings meeting ON meeting.id = j.meeting_id JOIN memberships m ON m.id = p.membership_id
    JOIN push_subscriptions s ON s.id = j.subscription_id
    UNION ALL
    SELECT a.id, d.team_id, d.meeting_id, m.account_id, CASE d.kind WHEN 'ABSENT_MINUTES' THEN d.kind ELSE 'NOTICE' END,
        a.status, a.attempt_count, a.queued_at, CASE WHEN a.status = 'ACCEPTED' THEN a.finished_at END,
        a.error_code, s.revoked_at, a.queued_at + INTERVAL '24 hours',
        (m.revoked_at IS NULL AND s.revoked_at IS NULL AND s.updated_at = a.subscription_updated_at)
    FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id = a.recipient_id
    JOIN notice_dispatches d ON d.id = r.dispatch_id JOIN memberships m ON m.id = r.membership_id
    JOIN push_subscriptions s ON s.id = a.subscription_id;
