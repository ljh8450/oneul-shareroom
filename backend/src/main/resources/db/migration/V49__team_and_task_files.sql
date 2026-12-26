-- V14 used an unnamed check to require every team file to originate in a meeting.
DO $$
DECLARE
    scope_check name;
BEGIN
    SELECT conname INTO STRICT scope_check FROM pg_constraint
    WHERE conrelid = 'file_assets'::regclass AND contype = 'c'
      AND pg_get_constraintdef(oid) LIKE '%meeting_id IS NULL%team_id IS NULL%';
    EXECUTE format('ALTER TABLE file_assets DROP CONSTRAINT %I', scope_check);
END;
$$;

ALTER TABLE preparations ADD UNIQUE (team_id, meeting_id, id);
ALTER TABLE team_goals ADD UNIQUE (team_id, id);

ALTER TABLE file_assets
    ADD COLUMN preparation_id UUID,
    ADD COLUMN goal_id UUID,
    ADD FOREIGN KEY (team_id) REFERENCES teams (id),
    ADD FOREIGN KEY (team_id, meeting_id, preparation_id) REFERENCES preparations (team_id, meeting_id, id),
    ADD FOREIGN KEY (team_id, goal_id) REFERENCES team_goals (team_id, id),
    ADD CONSTRAINT file_assets_target_check CHECK (
        (meeting_id IS NULL OR team_id IS NOT NULL)
        AND (preparation_id IS NULL OR meeting_id IS NOT NULL)
        AND (goal_id IS NULL OR (team_id IS NOT NULL AND meeting_id IS NULL))
    );

CREATE INDEX file_assets_preparation_idx ON file_assets (preparation_id, id)
    WHERE preparation_id IS NOT NULL AND revoked_at IS NULL;
CREATE INDEX file_assets_goal_idx ON file_assets (goal_id, id)
    WHERE goal_id IS NOT NULL AND revoked_at IS NULL;

-- Standalone team files have no source meeting. Existing meeting and version limits still apply.
CREATE OR REPLACE VIEW visible_team_files AS
    SELECT f.* FROM file_assets f JOIN effective_team_entitlements e ON e.team_id = f.team_id
    WHERE f.revoked_at IS NULL AND (e.version_history_enabled OR NOT EXISTS (
        SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version))
    AND (f.meeting_id IS NULL
        OR EXISTS (SELECT 1 FROM visible_team_meetings m WHERE m.team_id = f.team_id AND m.id = f.meeting_id)
        OR EXISTS (SELECT 1 FROM meeting_file_versions link JOIN visible_team_meetings m ON m.team_id = link.team_id
            AND m.id = link.meeting_id WHERE link.team_id = f.team_id AND link.file_id = f.id));
