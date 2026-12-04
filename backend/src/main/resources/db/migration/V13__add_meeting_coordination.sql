ALTER TABLE preparations
    ADD COLUMN version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    ADD COLUMN revoked_at TIMESTAMPTZ;

CREATE TABLE meeting_availability (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    candidate_times JSONB NOT NULL CHECK (jsonb_typeof(candidate_times) = 'array'),
    updated_at TIMESTAMPTZ NOT NULL,
    PRIMARY KEY (meeting_id, membership_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, membership_id) REFERENCES memberships (team_id, id)
);

CREATE TABLE meeting_attendance_versions (
    team_id UUID NOT NULL,
    meeting_id UUID PRIMARY KEY,
    version INTEGER NOT NULL CHECK (version >= 2),
    confirmed_at TIMESTAMPTZ,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);

CREATE TABLE meeting_attendance (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL REFERENCES meeting_attendance_versions (meeting_id),
    membership_id UUID NOT NULL,
    status VARCHAR(7) NOT NULL CHECK (status IN ('PRESENT', 'ABSENT', 'UNKNOWN')),
    PRIMARY KEY (meeting_id, membership_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, membership_id) REFERENCES memberships (team_id, id)
);

CREATE TABLE meeting_minutes_drafts (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL UNIQUE,
    version INTEGER NOT NULL CHECK (version >= 2),
    template_material_id UUID,
    assignee_membership_id UUID,
    content JSONB NOT NULL,
    UNIQUE (team_id, meeting_id, id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, template_material_id) REFERENCES materials (team_id, id),
    FOREIGN KEY (team_id, assignee_membership_id) REFERENCES memberships (team_id, id)
);

CREATE TABLE minutes_publications (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    draft_id UUID NOT NULL,
    draft_version INTEGER NOT NULL CHECK (draft_version >= 2),
    content JSONB NOT NULL,
    published_at TIMESTAMPTZ NOT NULL,
    UNIQUE (meeting_id, draft_id, draft_version),
    FOREIGN KEY (team_id, meeting_id, draft_id) REFERENCES meeting_minutes_drafts (team_id, meeting_id, id)
);

CREATE INDEX minutes_publications_latest_idx ON minutes_publications (meeting_id, draft_version DESC);
