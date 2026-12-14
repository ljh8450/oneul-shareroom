-- Every accepted relationship has its own history. Re-adding someone creates a new id.
CREATE TABLE friendships (
    id UUID PRIMARY KEY,
    sender UUID NOT NULL REFERENCES accounts(id),
    recipient UUID NOT NULL REFERENCES accounts(id),
    created_at TIMESTAMPTZ NOT NULL,
    accepted_at TIMESTAMPTZ,
    ended_at TIMESTAMPTZ,
    CHECK (sender <> recipient)
);
CREATE UNIQUE INDEX one_open_friendship ON friendships (least(sender,recipient), greatest(sender,recipient))
    WHERE ended_at IS NULL;
CREATE INDEX friends_received ON friendships (recipient) WHERE ended_at IS NULL;
CREATE INDEX friends_sent ON friendships (sender) WHERE ended_at IS NULL;

CREATE TABLE friend_chat_messages (
    id UUID PRIMARY KEY,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    friendship_id UUID NOT NULL REFERENCES friendships(id) ON DELETE CASCADE,
    author_id UUID NOT NULL REFERENCES accounts(id),
    body VARCHAR(2000) NOT NULL CHECK (length(trim(body)) > 0),
    created_at TIMESTAMPTZ NOT NULL
);
CREATE UNIQUE INDEX friend_chat_history ON friend_chat_messages (friendship_id, sequence DESC);

CREATE TABLE team_chat_messages (
    id UUID PRIMARY KEY,
    sequence BIGINT GENERATED ALWAYS AS IDENTITY,
    team_id UUID NOT NULL,
    author_membership_id UUID NOT NULL,
    body VARCHAR(2000) NOT NULL CHECK (length(trim(body)) > 0),
    created_at TIMESTAMPTZ NOT NULL,
    FOREIGN KEY (team_id, author_membership_id) REFERENCES memberships(team_id, id)
);
CREATE UNIQUE INDEX team_chat_history ON team_chat_messages (team_id, sequence DESC);

-- Retain shared team records under the anonymized account, clear private conversations.
CREATE FUNCTION clear_private_chats() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM friendships WHERE sender = NEW.id OR recipient = NEW.id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER account_private_chats AFTER UPDATE OF deleted_at ON accounts
    FOR EACH ROW WHEN (NEW.deleted_at IS NOT NULL AND OLD.deleted_at IS NULL)
    EXECUTE FUNCTION clear_private_chats();
