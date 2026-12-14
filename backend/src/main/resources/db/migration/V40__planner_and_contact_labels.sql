ALTER TABLE friendships ADD COLUMN sender_note VARCHAR(40), ADD COLUMN recipient_note VARCHAR(40);
ALTER TABLE memberships ADD COLUMN position_label VARCHAR(24);
ALTER TABLE reflections ADD COLUMN schedule_ids JSONB NOT NULL DEFAULT '[]';

CREATE TABLE friend_invitations (
    owner_id UUID PRIMARY KEY REFERENCES accounts(id) ON DELETE CASCADE,
    token_hash BYTEA NOT NULL UNIQUE,
    expires_at TIMESTAMPTZ NOT NULL
);

CREATE OR REPLACE FUNCTION clear_private_chats() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    DELETE FROM friend_invitations WHERE owner_id = NEW.id;
    DELETE FROM friendships WHERE sender = NEW.id OR recipient = NEW.id;
    UPDATE memberships SET position_label = NULL WHERE account_id = NEW.id;
    RETURN NEW;
END;
$$;
