-- An activation and an event have a total order even when both happen in the same millisecond.
CREATE SEQUENCE team_notice_generation;
CREATE TABLE team_notice_policies (
    team_id uuid PRIMARY KEY REFERENCES teams,
    scope text NOT NULL CHECK (scope IN ('ALL','LEADER','MEMBER')),
    schedule_since bigint, role_since bigint, assignment_since bigint
);
CREATE TABLE team_notice_choices (
    membership_id uuid PRIMARY KEY REFERENCES memberships,
    schedule_since bigint, role_since bigint, assignment_since bigint
);
CREATE FUNCTION forget_team_notice_choices() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM team_notice_choices WHERE membership_id=NEW.id;
    RETURN NULL;
END $$;
CREATE TRIGGER forget_team_notice_choices AFTER UPDATE OF revoked_at ON memberships
    FOR EACH ROW WHEN (NEW.revoked_at IS NOT NULL) EXECUTE FUNCTION forget_team_notice_choices();

-- Keep only the latest change to each source. No historical changes are imported on upgrade.
CREATE TABLE team_notice_events (
    kind text NOT NULL CHECK (kind IN ('SCHEDULE','PREPARATION','MINUTES')),
    source_id uuid NOT NULL,
    team_id uuid NOT NULL,
    meeting_id uuid NOT NULL,
    generation bigint NOT NULL,
    due_at timestamptz NOT NULL,
    PRIMARY KEY(kind,source_id),
    FOREIGN KEY(team_id,meeting_id) REFERENCES meetings(team_id,id)
);
CREATE INDEX team_notice_events_team_idx ON team_notice_events(team_id, meeting_id);
CREATE FUNCTION capture_team_notice_change() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    source uuid;
    meeting uuid;
    due timestamptz;
BEGIN
    CASE TG_ARGV[0]
        WHEN 'SCHEDULE' THEN
            source := NEW.id; meeting := NEW.id; due := NEW.updated_at;
        WHEN 'PREPARATION' THEN
            IF NOT EXISTS(SELECT 1 FROM meetings m JOIN meetings previous ON previous.id=m.previous_meeting_id
                    WHERE m.id=NEW.meeting_id AND previous.status='COMPLETED') THEN RETURN NULL; END IF;
            source := NEW.id; meeting := NEW.meeting_id; due := statement_timestamp();
        WHEN 'MINUTES' THEN
            IF EXISTS (SELECT 1 FROM (
                SELECT content FROM minutes_publications WHERE meeting_id=NEW.meeting_id
                    AND draft_version<NEW.draft_version ORDER BY draft_version DESC LIMIT 1
            ) prior WHERE prior.content=NEW.content) THEN RETURN NULL; END IF;
            source := NEW.meeting_id; meeting := NEW.meeting_id; due := NEW.published_at;
    END CASE;
    INSERT INTO team_notice_events VALUES (TG_ARGV[0],source,NEW.team_id,meeting,nextval('team_notice_generation'),due)
    ON CONFLICT(kind,source_id) DO UPDATE SET generation=EXCLUDED.generation,due_at=EXCLUDED.due_at;
    RETURN NULL;
END $$;
CREATE TRIGGER notice_new_confirmed_schedule AFTER INSERT ON meetings FOR EACH ROW
    WHEN (NEW.status='SCHEDULED') EXECUTE FUNCTION capture_team_notice_change('SCHEDULE');
CREATE TRIGGER notice_schedule_change AFTER UPDATE ON meetings FOR EACH ROW
    WHEN ((OLD.status,OLD.starts_at) IS DISTINCT FROM (NEW.status,NEW.starts_at)
        AND NEW.status <> 'COMPLETED' AND (OLD.status='SCHEDULED' OR NEW.status IN ('SCHEDULED','CANCELED')))
    EXECUTE FUNCTION capture_team_notice_change('SCHEDULE');
CREATE TRIGGER notice_new_preparation AFTER INSERT ON preparations FOR EACH ROW
    WHEN (NEW.assignee_membership_id IS NOT NULL) EXECUTE FUNCTION capture_team_notice_change('PREPARATION');
CREATE TRIGGER notice_changed_preparation AFTER UPDATE ON preparations FOR EACH ROW
    WHEN ((NEW.title,NEW.assignee_membership_id,NEW.due_kind,NEW.fixed_due_at,NEW.revoked_at)
        IS DISTINCT FROM (OLD.title,OLD.assignee_membership_id,OLD.due_kind,OLD.fixed_due_at,OLD.revoked_at))
    EXECUTE FUNCTION capture_team_notice_change('PREPARATION');
CREATE TRIGGER notice_published_minutes AFTER INSERT ON minutes_publications FOR EACH ROW
    EXECUTE FUNCTION capture_team_notice_change('MINUTES');

CREATE VIEW team_notice_audience AS
SELECT m.team_id,m.id AS membership_id,m.account_id,m.role,p.scope,
    greatest(p.schedule_since,c.schedule_since) AS schedule_since,
    greatest(p.role_since,c.role_since) AS role_since,
    greatest(p.assignment_since,c.assignment_since) AS assignment_since,
    p.schedule_since IS NOT NULL AND c.schedule_since IS NOT NULL AS schedule_on,
    p.role_since IS NOT NULL AND c.role_since IS NOT NULL AS role_on,
    p.assignment_since IS NOT NULL AND c.assignment_since IS NOT NULL AS assignment_on
FROM memberships m JOIN team_notice_policies p ON p.team_id=m.team_id
JOIN team_notice_choices c ON c.membership_id=m.id
WHERE m.revoked_at IS NULL AND (p.scope='ALL' OR p.scope=m.role);

CREATE VIEW team_notice_reservations AS
SELECT e.kind,e.source_id,e.generation,a.team_id,m.id AS meeting_id,a.membership_id,a.schedule_since AS activation,
    e.due_at,least(e.due_at+interval '1 day',CASE WHEN m.status='SCHEDULED' THEN m.starts_at END) AS expires_at,
    CASE m.status WHEN 'CANCELED' THEN '회차 일정이 취소됐어요' ELSE '회차 일정이 변경됐어요' END AS title,
    m.title || ' · ' || CASE m.status WHEN 'CANCELED' THEN '취소' WHEN 'UNSCHEDULED' THEN '시각 미정'
        ELSE to_char(m.starts_at AT TIME ZONE 'Asia/Seoul','YYYY-MM-DD HH24:MI') || ' (서울)' END AS body
FROM team_notice_events e JOIN visible_team_meetings m ON m.id=e.meeting_id JOIN team_notice_audience a ON a.team_id=m.team_id
WHERE e.kind='SCHEDULE' AND m.status<>'COMPLETED' AND a.schedule_on AND a.schedule_since<e.generation
UNION ALL
SELECT 'ROLE',m.id,m.schedule_revision::bigint,m.team_id,m.id,a.membership_id,a.role_since,m.starts_at-interval '10 minutes',m.starts_at,
    '시작 10분 전 · 역할별 준비',left(m.title || ' · ' || CASE a.role WHEN 'LEADER' THEN '팀장: 진행 순서와 준비 상태를 확인하세요.'
       ELSE '멤버: 회차 자료와 준비 항목을 확인하세요.' END || coalesce(' 내 담당: ' || tasks.titles,''),2000)
FROM meetings m JOIN team_notice_audience a ON a.team_id=m.team_id
LEFT JOIN LATERAL (SELECT string_agg(p.title,', ' ORDER BY p.position,p.id) AS titles FROM preparations p
    WHERE p.meeting_id=m.id AND p.assignee_membership_id=a.membership_id AND p.revoked_at IS NULL) tasks ON TRUE
WHERE m.status='SCHEDULED' AND a.role_on
UNION ALL
SELECT e.kind,e.source_id,e.generation,m.team_id,m.id,a.membership_id,a.assignment_since,e.due_at,e.due_at+interval '1 day',
    '다음 회차 준비를 맡았어요',m.title || ' · ' || p.title
FROM team_notice_events e JOIN visible_team_meetings m ON m.id=e.meeting_id JOIN preparations p ON p.id=e.source_id
JOIN team_notice_audience a ON a.team_id=m.team_id AND a.membership_id=p.assignee_membership_id
WHERE e.kind='PREPARATION' AND p.revoked_at IS NULL AND m.status IN ('UNSCHEDULED','SCHEDULED')
    AND a.assignment_on AND a.assignment_since<e.generation
UNION ALL
SELECT e.kind,e.source_id,e.generation,m.team_id,m.id,a.membership_id,a.assignment_since,e.due_at,e.due_at+interval '1 day',
    '회의록에서 담당자로 지정됐어요',left(m.title || ' · ' || (pub.content->>'title') || coalesce(' · ' ||
        (SELECT block->>'body' FROM jsonb_array_elements(pub.content->'blocks') block WHERE block->>'title'='결정' LIMIT 1),''),2000)
FROM team_notice_events e JOIN visible_team_meetings m ON m.id=e.meeting_id
JOIN LATERAL (SELECT content FROM minutes_publications WHERE meeting_id=m.id ORDER BY draft_version DESC LIMIT 1) pub ON TRUE
JOIN team_notice_audience a ON a.team_id=m.team_id AND a.membership_id::text=pub.content->>'assigneeMembershipId'
WHERE e.kind='MINUTES' AND m.status='COMPLETED' AND a.assignment_on AND a.assignment_since<e.generation;

CREATE TABLE team_notice_publications (
    dispatch_id uuid PRIMARY KEY REFERENCES notice_dispatches,
    kind text NOT NULL, source_id uuid NOT NULL, generation bigint NOT NULL,
    membership_id uuid NOT NULL REFERENCES memberships, activation bigint NOT NULL,
    UNIQUE(kind,source_id,generation,membership_id)
);
CREATE VIEW current_team_notice_publications AS
SELECT n.dispatch_id,r.expires_at,r.body,
    CASE WHEN n.kind='MINUTES' THEN (SELECT pub.id FROM minutes_publications pub
          WHERE pub.meeting_id=r.meeting_id ORDER BY pub.draft_version DESC LIMIT 1) END AS publication_id
FROM team_notice_publications n JOIN team_notice_reservations r USING(kind,source_id,generation,membership_id,activation);

CREATE VIEW team_notice_basic_deliveries AS
SELECT a.id,j.status
FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id=a.recipient_id
JOIN team_notice_publications n ON n.dispatch_id=r.dispatch_id AND n.kind='ROLE'
JOIN reminder_jobs j ON (j.meeting_id,j.schedule_revision,j.subscription_id)=(n.source_id,n.generation,a.subscription_id);

-- Operator retries use the same current recipient and deadline as the device worker.
CREATE OR REPLACE VIEW support_deliveries AS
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
        a.error_code, s.revoked_at, least(a.queued_at + INTERVAL '24 hours',live.expires_at),
        (m.revoked_at IS NULL AND s.revoked_at IS NULL AND s.updated_at = a.subscription_updated_at AND (auto.dispatch_id IS NULL OR live.dispatch_id IS NOT NULL))
    FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id = a.recipient_id
    JOIN notice_dispatches d ON d.id = r.dispatch_id JOIN memberships m ON m.id = r.membership_id
    JOIN push_subscriptions s ON s.id = a.subscription_id
    LEFT JOIN team_notice_publications auto ON auto.dispatch_id=d.id
    LEFT JOIN current_team_notice_publications live ON live.dispatch_id=auto.dispatch_id;
