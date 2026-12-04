CREATE TABLE team_templates (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL REFERENCES teams (id),
    kind VARCHAR(14) NOT NULL CHECK (kind IN ('STUDY_AGENDA', 'PROJECT_AGENDA', 'MINUTES', 'PRESENTATION', 'REFLECTION')),
    archived_at TIMESTAMPTZ,
    UNIQUE (team_id, id)
);

CREATE TABLE template_versions (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    template_id UUID NOT NULL,
    number INTEGER NOT NULL CHECK (number >= 1),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    body VARCHAR(4000) NOT NULL CHECK (btrim(body) <> ''),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (template_id, number),
    UNIQUE (team_id, id),
    FOREIGN KEY (team_id, template_id) REFERENCES team_templates (team_id, id)
);

CREATE TABLE meeting_template_versions (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    template_version_id UUID NOT NULL,
    PRIMARY KEY (meeting_id, template_version_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, template_version_id) REFERENCES template_versions (team_id, id)
);

CREATE TABLE file_assets (
    id UUID PRIMARY KEY,
    root_id UUID NOT NULL,
    source_file_id UUID UNIQUE REFERENCES file_assets (id),
    version INTEGER NOT NULL CHECK (version >= 1),
    owner_id UUID NOT NULL REFERENCES accounts (id),
    team_id UUID,
    meeting_id UUID,
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('ATTACHMENT', 'CAPTURE')),
    name VARCHAR(255) NOT NULL,
    content_type VARCHAR(120) NOT NULL,
    content BYTEA NOT NULL CHECK (octet_length(content) BETWEEN 1 AND 10485760),
    size INTEGER NOT NULL CHECK (size = octet_length(content)),
    created_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ,
    UNIQUE (team_id, id),
    UNIQUE (root_id, version),
    FOREIGN KEY (root_id) REFERENCES file_assets (id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    CHECK ((meeting_id IS NULL) = (team_id IS NULL)),
    CHECK ((version = 1 AND root_id = id AND source_file_id IS NULL)
        OR (version > 1 AND root_id <> id AND source_file_id IS NOT NULL))
);

CREATE INDEX file_assets_team_idx ON file_assets (team_id, id) WHERE revoked_at IS NULL AND team_id IS NOT NULL;
CREATE INDEX file_assets_owner_idx ON file_assets (owner_id, id) WHERE revoked_at IS NULL AND team_id IS NULL;

CREATE TABLE meeting_file_versions (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    file_id UUID NOT NULL,
    PRIMARY KEY (meeting_id, file_id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, file_id) REFERENCES file_assets (team_id, id)
);
