ALTER TABLE minutes_publications ADD UNIQUE (team_id, meeting_id, id);

CREATE TABLE notice_dispatches (
    id UUID PRIMARY KEY,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    team_id UUID NOT NULL REFERENCES teams (id),
    meeting_id UUID,
    source_message_id UUID,
    publication_id UUID UNIQUE,
    kind VARCHAR(14) NOT NULL CHECK (kind IN ('DIRECT', 'TEAM', 'ABSENT_MINUTES')),
    title VARCHAR(120) NOT NULL,
    body VARCHAR(2000) NOT NULL,
    deliver_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(9) NOT NULL CHECK (status IN ('PENDING', 'PUBLISHED', 'CANCELED')),
    UNIQUE (team_id, id),
    CHECK ((kind = 'ABSENT_MINUTES') = (publication_id IS NOT NULL)),
    CHECK (meeting_id IS NOT NULL OR (source_message_id IS NULL AND publication_id IS NULL)),
    FOREIGN KEY (team_id, meeting_id) REFERENCES meetings (team_id, id),
    FOREIGN KEY (team_id, meeting_id, source_message_id) REFERENCES meeting_chat_messages (team_id, meeting_id, id),
    FOREIGN KEY (team_id, meeting_id, publication_id) REFERENCES minutes_publications (team_id, meeting_id, id)
);
CREATE INDEX notice_dispatches_team_idx ON notice_dispatches (team_id, sequence DESC);
CREATE INDEX notice_dispatches_due_idx ON notice_dispatches (deliver_at, sequence) WHERE status = 'PENDING';

CREATE TABLE notice_targets (
    team_id UUID NOT NULL,
    dispatch_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    PRIMARY KEY (dispatch_id, membership_id),
    FOREIGN KEY (team_id, dispatch_id) REFERENCES notice_dispatches (team_id, id),
    FOREIGN KEY (team_id, membership_id) REFERENCES memberships (team_id, id)
);

CREATE TABLE notice_recipients (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    sequence BIGINT GENERATED ALWAYS AS IDENTITY UNIQUE,
    team_id UUID NOT NULL,
    dispatch_id UUID NOT NULL,
    membership_id UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    read_at TIMESTAMPTZ,
    UNIQUE (dispatch_id, membership_id),
    FOREIGN KEY (team_id, dispatch_id) REFERENCES notice_dispatches (team_id, id),
    FOREIGN KEY (team_id, membership_id) REFERENCES memberships (team_id, id)
);
CREATE INDEX notice_recipients_inbox_idx ON notice_recipients (membership_id, sequence DESC);

CREATE TABLE notice_delivery_attempts (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    recipient_id UUID NOT NULL REFERENCES notice_recipients (id),
    subscription_id UUID NOT NULL REFERENCES push_subscriptions (id),
    subscription_updated_at TIMESTAMPTZ NOT NULL,
    queued_at TIMESTAMPTZ NOT NULL,
    attempted_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    status VARCHAR(9) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'SENDING', 'ACCEPTED', 'FAILED', 'CANCELED', 'UNKNOWN')),
    error_code VARCHAR(32),
    UNIQUE (recipient_id, subscription_id)
);
CREATE INDEX notice_delivery_pending_idx ON notice_delivery_attempts (queued_at, id) WHERE status = 'PENDING';
CREATE INDEX notice_delivery_sending_idx ON notice_delivery_attempts (attempted_at) WHERE status = 'SENDING';
