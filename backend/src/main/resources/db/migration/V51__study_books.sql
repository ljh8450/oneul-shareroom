-- The captured copy of a preparation is a personal task too. Existing timers
-- and intervals remain unassigned. Deleting a task preserves the focus history.
ALTER TABLE study_timers
    ADD COLUMN task_id UUID REFERENCES personal_tasks(id) ON DELETE SET NULL;
ALTER TABLE study_intervals
    ADD COLUMN task_id UUID REFERENCES personal_tasks(id) ON DELETE SET NULL;
CREATE INDEX study_timer_task ON study_timers(task_id) WHERE task_id IS NOT NULL;
CREATE INDEX study_interval_task ON study_intervals(task_id) WHERE task_id IS NOT NULL;

-- Separate presenters may share together. A second tab of the same member cannot.
CREATE UNIQUE INDEX meeting_media_presenter_idx ON meeting_media_peers
    (room_key, (coalesce(membership_id, friend_account))) WHERE screen;
DROP INDEX meeting_media_screen_idx;

-- Community recruitment is opt-in. No free text, public account identifiers or invitation tokens.
CREATE TABLE community_posts (
    id UUID PRIMARY KEY,
    owner_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    team_id UUID REFERENCES teams(id) ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK (kind IN ('FRIEND','TEAM')),
    topic TEXT NOT NULL CHECK (topic IN ('LANGUAGE','CODING','EXAM','CAREER','READING','GENERAL')),
    slot TEXT NOT NULL CHECK (slot IN ('MORNING','AFTERNOON','EVENING','FLEXIBLE')),
    rhythm TEXT NOT NULL CHECK (rhythm IN ('DAILY','WEEKDAY','WEEKEND','WEEKLY')),
    style TEXT NOT NULL CHECK (style IN ('FOCUS','CHECKIN','REVIEW','QUESTION')),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    closed_at TIMESTAMPTZ,
    CHECK ((kind = 'TEAM') = (team_id IS NOT NULL)),
    CHECK (expires_at > created_at AND expires_at <= created_at + interval '168 hours')
);
CREATE UNIQUE INDEX community_one_per_kind ON community_posts(owner_id, kind) WHERE closed_at IS NULL;
CREATE UNIQUE INDEX community_one_per_team ON community_posts(team_id) WHERE team_id IS NOT NULL AND closed_at IS NULL;
CREATE INDEX community_recent ON community_posts(created_at DESC, id DESC) WHERE closed_at IS NULL;
CREATE INDEX community_by_owner ON community_posts(owner_id, created_at DESC);

CREATE TABLE community_applications (
    id UUID PRIMARY KEY,
    post_id UUID NOT NULL REFERENCES community_posts(id) ON DELETE CASCADE,
    applicant_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    intent TEXT NOT NULL CHECK (intent IN ('ROUTINE','MOTIVATION','LEARN')),
    status TEXT NOT NULL CHECK (status IN ('PENDING','APPROVED','WITHDRAWN','DECLINED','JOINED')),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    UNIQUE (post_id, applicant_id)
);
CREATE INDEX community_by_applicant ON community_applications(applicant_id, created_at DESC);

CREATE TABLE community_blocks (
    id UUID PRIMARY KEY,
    blocker_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    blocked_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (blocker_id, blocked_id),
    CHECK (blocker_id <> blocked_id)
);
CREATE INDEX community_blocked ON community_blocks(blocked_id);

CREATE TABLE community_flags (
    post_id UUID NOT NULL REFERENCES community_posts(id) ON DELETE CASCADE,
    reporter_id UUID NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    reason TEXT NOT NULL CHECK (reason IN ('HIDE','SPAM','IMPERSONATION','UNSAFE')),
    created_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (post_id, reporter_id)
);
CREATE INDEX community_reporter ON community_flags(reporter_id);

-- Pin to the migration schema and run with the caller's existing DML rights.
CREATE FUNCTION erase_community() RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER AS $$
BEGIN
    DELETE FROM community_posts WHERE owner_id = NEW.id;
    DELETE FROM community_applications WHERE applicant_id = NEW.id;
    DELETE FROM community_blocks WHERE blocker_id = NEW.id OR blocked_id = NEW.id;
    DELETE FROM community_flags WHERE reporter_id = NEW.id;
    RETURN NEW;
END;
$$;
CREATE FUNCTION close_leader_recruitment() RETURNS trigger LANGUAGE plpgsql SECURITY INVOKER AS $$
BEGIN
    UPDATE community_posts SET closed_at = CURRENT_TIMESTAMP
    WHERE owner_id = OLD.account_id AND team_id = OLD.team_id AND closed_at IS NULL;
    RETURN NEW;
END;
$$;
DO $$
BEGIN
    EXECUTE format('ALTER FUNCTION %I.erase_community() SET search_path TO pg_catalog, %I, pg_temp',
        current_schema(), current_schema());
    EXECUTE format('ALTER FUNCTION %I.close_leader_recruitment() SET search_path TO pg_catalog, %I, pg_temp',
        current_schema(), current_schema());
END;
$$;
CREATE TRIGGER erase_account_community AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (OLD.deleted_at IS NULL AND NEW.deleted_at IS NOT NULL)
    EXECUTE FUNCTION erase_community();
CREATE TRIGGER end_leader_recruitment AFTER UPDATE OF role, revoked_at ON memberships
    FOR EACH ROW WHEN (OLD.role = 'LEADER' AND OLD.revoked_at IS NULL
        AND (NEW.role <> 'LEADER' OR NEW.revoked_at IS NOT NULL))
    EXECUTE FUNCTION close_leader_recruitment();
