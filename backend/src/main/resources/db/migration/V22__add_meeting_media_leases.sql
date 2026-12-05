CREATE UNLOGGED TABLE meeting_media_peers (
    id UUID PRIMARY KEY,
    join_key UUID NOT NULL,
    meeting_id UUID NOT NULL REFERENCES meetings ON DELETE CASCADE,
    membership_id UUID NOT NULL REFERENCES memberships ON DELETE CASCADE,
    joined_at TIMESTAMPTZ NOT NULL,
    session_primary_id CHAR(36) NOT NULL REFERENCES spring_session ON DELETE CASCADE,
    expires_at TIMESTAMPTZ NOT NULL,
    microphone BOOLEAN NOT NULL DEFAULT FALSE,
    camera BOOLEAN NOT NULL DEFAULT FALSE,
    screen BOOLEAN NOT NULL DEFAULT FALSE,
    UNIQUE (meeting_id, session_primary_id)
);
CREATE INDEX meeting_media_room_idx ON meeting_media_peers (meeting_id);
CREATE INDEX meeting_media_expiry_idx ON meeting_media_peers (expires_at);
CREATE UNIQUE INDEX meeting_media_screen_idx ON meeting_media_peers (meeting_id) WHERE screen;

CREATE VIEW active_meeting_media_peers AS
    SELECT p.*, m.account_id, s.session_id
    FROM meeting_media_peers p
    JOIN meetings r ON r.id = p.meeting_id AND r.status IN ('SCHEDULED', 'UNSCHEDULED')
    JOIN memberships m ON m.id = p.membership_id AND m.team_id = r.team_id
        AND m.revoked_at IS NULL AND m.joined_at = p.joined_at
    JOIN spring_session s ON s.primary_id = p.session_primary_id AND s.principal_name = m.account_id::text
        AND NOT s.push_logout_started AND s.expiry_time > EXTRACT(EPOCH FROM clock_timestamp()) * 1000
    WHERE p.expires_at > clock_timestamp();

CREATE UNLOGGED TABLE meeting_media_signals (
    sequence BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    sender UUID NOT NULL REFERENCES meeting_media_peers ON DELETE CASCADE,
    recipient UUID NOT NULL REFERENCES meeting_media_peers ON DELETE CASCADE,
    kind VARCHAR(6) NOT NULL CHECK (kind IN ('offer', 'answer')),
    sdp TEXT NOT NULL CHECK (octet_length(sdp) BETWEEN 1 AND 65536),
    UNIQUE (sender, recipient),
    CHECK (sender <> recipient)
);
CREATE INDEX meeting_media_inbox_idx ON meeting_media_signals (recipient, sequence);
