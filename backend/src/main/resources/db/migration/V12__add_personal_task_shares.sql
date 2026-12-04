CREATE TABLE personal_task_shares (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    shared_by_membership_id UUID NOT NULL,
    source_task_id UUID NOT NULL REFERENCES personal_tasks (id),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    due_at TIMESTAMPTZ,
    shared_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, shared_by_membership_id) REFERENCES memberships (team_id, id)
);

CREATE UNIQUE INDEX personal_task_shares_active_source_idx ON personal_task_shares (team_id, meeting_id, source_task_id)
    WHERE revoked_at IS NULL;
CREATE INDEX personal_task_shares_active_member_idx ON personal_task_shares (team_id, shared_by_membership_id)
    WHERE revoked_at IS NULL;
