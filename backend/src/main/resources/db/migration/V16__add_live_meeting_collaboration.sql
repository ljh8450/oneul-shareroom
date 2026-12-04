CREATE TABLE presentation_states (
    meeting_id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    draft_id UUID NOT NULL,
    draft_version INTEGER NOT NULL,
    status VARCHAR(5) NOT NULL CHECK (status IN ('LIVE', 'ENDED')),
    mode VARCHAR(10) NOT NULL CHECK (mode IN ('SLIDES', 'DISCUSSION')),
    slide_index INTEGER NOT NULL CHECK (slide_index > 0),
    version INTEGER NOT NULL CHECK (version >= 2),
    updated_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, draft_id, draft_version) REFERENCES meeting_document_versions (team_id, draft_id, version)
);
CREATE INDEX presentation_states_live_team_idx ON presentation_states (team_id, updated_at DESC) WHERE status = 'LIVE';

CREATE TABLE meeting_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    kind VARCHAR(10) NOT NULL CHECK (kind IN ('STAGE', 'FEEDBACK', 'CHAT', 'TRANSFER', 'DRAFT')),
    resource_id UUID NOT NULL,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);
CREATE INDEX meeting_events_room_idx ON meeting_events (meeting_id, id);

CREATE TABLE meeting_feedback (
    id UUID PRIMARY KEY,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    author_membership_id UUID NOT NULL,
    kind VARCHAR(8) NOT NULL CHECK (kind IN ('QUESTION', 'FEEDBACK')),
    body VARCHAR(4000) NOT NULL CHECK (btrim(body) <> ''),
    anchor JSONB NOT NULL,
    status VARCHAR(8) NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'RESOLVED')),
    version INTEGER NOT NULL DEFAULT 1 CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (team_id, meeting_id, id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, author_membership_id) REFERENCES memberships (team_id, id)
);
CREATE INDEX meeting_feedback_room_idx ON meeting_feedback (meeting_id, sequence DESC);

CREATE TABLE meeting_chat_messages (
    id UUID PRIMARY KEY,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    author_membership_id UUID NOT NULL,
    body VARCHAR(2000) NOT NULL CHECK (btrim(body) <> ''),
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (team_id, meeting_id, id),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, author_membership_id) REFERENCES memberships (team_id, id)
);
CREATE INDEX meeting_chat_room_idx ON meeting_chat_messages (meeting_id, sequence DESC);

CREATE TABLE meeting_notice_message_sources (
    meeting_id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    message_id UUID NOT NULL,
    selected_by UUID NOT NULL,
    FOREIGN KEY (team_id, meeting_id, message_id) REFERENCES meeting_chat_messages (team_id, meeting_id, id),
    FOREIGN KEY (team_id, selected_by) REFERENCES memberships (team_id, id)
);

CREATE TABLE meeting_followup_agenda (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    body VARCHAR(4000) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);
CREATE INDEX meeting_followup_agenda_room_idx ON meeting_followup_agenda (meeting_id, created_at, id);

CREATE TABLE feedback_transfers (
    id UUID PRIMARY KEY,
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    target VARCHAR(16) NOT NULL CHECK (target IN ('NEXT_AGENDA', 'NEXT_PREPARATION', 'MY_TASK')),
    target_ref UUID NOT NULL,
    fingerprint BYTEA NOT NULL,
    destination_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    UNIQUE (team_id, meeting_id, id, target, target_ref),
    UNIQUE (meeting_id, target, target_ref, fingerprint),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id)
);

CREATE TABLE feedback_transfer_sources (
    team_id UUID NOT NULL,
    meeting_id UUID NOT NULL,
    transfer_id UUID NOT NULL,
    feedback_id UUID NOT NULL,
    source_version INTEGER NOT NULL CHECK (source_version >= 1),
    source_body VARCHAR(4000) NOT NULL,
    target VARCHAR(16) NOT NULL,
    target_ref UUID NOT NULL,
    PRIMARY KEY (feedback_id, target, target_ref),
    FOREIGN KEY (team_id, meeting_id, feedback_id) REFERENCES meeting_feedback (team_id, meeting_id, id),
    FOREIGN KEY (team_id, meeting_id, transfer_id, target, target_ref)
        REFERENCES feedback_transfers (team_id, meeting_id, id, target, target_ref)
);
CREATE INDEX feedback_transfer_sources_room_idx ON feedback_transfer_sources (meeting_id, transfer_id);
