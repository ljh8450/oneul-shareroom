CREATE TABLE meeting_document_drafts (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    author_membership_id UUID NOT NULL,
    kind VARCHAR(12) NOT NULL CHECK (kind IN ('AGENDA', 'PRESENTATION')),
    meeting_purpose VARCHAR(7) NOT NULL CHECK (meeting_purpose IN ('STUDY', 'PROJECT')),
    UNIQUE (team_id, id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, author_membership_id) REFERENCES memberships (team_id, id)
);
CREATE INDEX meeting_document_drafts_meeting_idx ON meeting_document_drafts (meeting_id, id);

CREATE TABLE meeting_document_versions (
    team_id UUID NOT NULL,
    draft_id UUID NOT NULL,
    version INTEGER NOT NULL CHECK (version >= 1),
    title VARCHAR(120) NOT NULL CHECK (btrim(title) <> ''),
    template_version_id UUID,
    content JSONB NOT NULL,
    shared_at TIMESTAMPTZ,
    PRIMARY KEY (draft_id, version),
    UNIQUE (team_id, draft_id, version),
    FOREIGN KEY (team_id, draft_id) REFERENCES meeting_document_drafts (team_id, id),
    FOREIGN KEY (team_id, template_version_id) REFERENCES template_versions (team_id, id)
);
CREATE INDEX meeting_document_versions_shared_idx ON meeting_document_versions (draft_id, version DESC)
    WHERE shared_at IS NOT NULL;

CREATE TABLE meeting_document_sources (
    team_id UUID NOT NULL,
    draft_id UUID NOT NULL,
    draft_version INTEGER NOT NULL,
    position INTEGER NOT NULL CHECK (position >= 0),
    material_id UUID,
    file_id UUID,
    PRIMARY KEY (draft_id, draft_version, position),
    FOREIGN KEY (team_id, draft_id, draft_version) REFERENCES meeting_document_versions (team_id, draft_id, version),
    FOREIGN KEY (team_id, material_id) REFERENCES materials (team_id, id),
    FOREIGN KEY (team_id, file_id) REFERENCES file_assets (team_id, id),
    CHECK ((material_id IS NULL) <> (file_id IS NULL))
);
