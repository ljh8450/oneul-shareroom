CREATE TABLE materials (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    source_meeting_id UUID NOT NULL,
    kind VARCHAR(9) NOT NULL CHECK (kind IN ('TEMPLATE', 'DECISION', 'REFERENCE')),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    url VARCHAR(2048) NOT NULL CHECK (url LIKE 'https://_%'),
    created_by UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    revoked_at TIMESTAMPTZ,
    UNIQUE (team_id, id),
    FOREIGN KEY (team_id, source_meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, created_by) REFERENCES memberships (team_id, account_id)
);

CREATE INDEX materials_public_team_idx ON materials (team_id, created_at DESC, id)
    WHERE revoked_at IS NULL;

CREATE TABLE meeting_materials (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    material_id UUID NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    PRIMARY KEY (meeting_id, material_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, material_id) REFERENCES materials (team_id, id)
);

CREATE INDEX meeting_materials_position_idx ON meeting_materials (meeting_id, position, material_id);
