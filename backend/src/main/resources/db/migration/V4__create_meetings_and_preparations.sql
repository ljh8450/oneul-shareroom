CREATE TABLE meetings (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    previous_meeting_id UUID UNIQUE,
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    status VARCHAR(11) NOT NULL CHECK (status IN ('UNSCHEDULED', 'SCHEDULED', 'COMPLETED', 'CANCELED')),
    starts_at TIMESTAMPTZ,
    call_url VARCHAR(2048),
    summary VARCHAR(4000),
    completed_at TIMESTAMPTZ,
    completed_by UUID,
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    schedule_revision INTEGER NOT NULL DEFAULT 1 CHECK (schedule_revision >= 1),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    UNIQUE (team_id, id),
    FOREIGN KEY (team_id, previous_meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, completed_by) REFERENCES memberships (team_id, account_id),
    CHECK (previous_meeting_id <> id),
    CHECK (status <> 'UNSCHEDULED' OR starts_at IS NULL),
    CHECK (status <> 'SCHEDULED' OR starts_at IS NOT NULL),
    CHECK (
        (status = 'COMPLETED' AND completed_at IS NOT NULL AND completed_by IS NOT NULL
            AND summary IS NOT NULL AND btrim(summary) <> '')
        OR (status <> 'COMPLETED' AND completed_at IS NULL AND completed_by IS NULL AND summary IS NULL)
    )
);

CREATE UNIQUE INDEX meetings_open_team_uk ON meetings (team_id)
    WHERE status IN ('UNSCHEDULED', 'SCHEDULED');
CREATE INDEX meetings_recent_team_idx ON meetings (team_id, updated_at DESC, id)
    WHERE status IN ('COMPLETED', 'CANCELED');

CREATE TABLE preparations (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    assignee_membership_id UUID,
    due_kind VARCHAR(13) NOT NULL CHECK (due_kind IN ('MEETING_START', 'FIXED')),
    fixed_due_at TIMESTAMPTZ,
    position INTEGER NOT NULL CHECK (position >= 0),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, assignee_membership_id) REFERENCES memberships (team_id, id),
    CHECK ((due_kind = 'FIXED') = (fixed_due_at IS NOT NULL))
);

CREATE INDEX preparations_meeting_position_idx ON preparations (meeting_id, position, id);
