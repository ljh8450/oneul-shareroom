-- The message owns its file. No standalone URL or cross-room file lookup.
CREATE TABLE chat_attachments (
    file_id UUID PRIMARY KEY,
    friend_message_id UUID UNIQUE REFERENCES friend_chat_messages(id) ON DELETE CASCADE,
    team_message_id UUID UNIQUE REFERENCES team_chat_messages(id) ON DELETE CASCADE,
    meeting_message_id UUID UNIQUE REFERENCES meeting_chat_messages(id) ON DELETE CASCADE,
    file_name VARCHAR(255) NOT NULL CHECK (length(trim(file_name)) > 0),
    content_type VARCHAR(80) NOT NULL,
    payload BYTEA NOT NULL CHECK (octet_length(payload) BETWEEN 1 AND 10485760),
    byte_count INTEGER GENERATED ALWAYS AS (octet_length(payload)) STORED,
    CHECK (num_nonnulls(friend_message_id, team_message_id, meeting_message_id) = 1)
);
