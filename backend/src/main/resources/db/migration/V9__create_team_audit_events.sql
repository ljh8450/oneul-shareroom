CREATE TABLE team_audit_events (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    actor_id UUID NOT NULL,
    kind VARCHAR(20) NOT NULL,
    previous_name VARCHAR(80),
    new_name VARCHAR(80),
    target_membership_id UUID,
    occurred_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (team_id, actor_id) REFERENCES memberships (team_id, account_id),
    FOREIGN KEY (team_id, target_membership_id) REFERENCES memberships (team_id, id),
    CHECK ((kind = 'NAME_CHANGED' AND previous_name IS NOT NULL AND new_name IS NOT NULL
            AND previous_name <> new_name AND target_membership_id IS NULL)
        OR (kind = 'LEADER_TRANSFERRED' AND previous_name IS NULL AND new_name IS NULL
            AND target_membership_id IS NOT NULL))
);

CREATE INDEX team_audit_events_team_time_idx ON team_audit_events (team_id, occurred_at DESC, id);
