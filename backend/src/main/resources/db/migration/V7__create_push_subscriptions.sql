-- Reject in-flight registrations after revocation commits and before Spring Session deletes the row.
ALTER TABLE spring_session ADD COLUMN push_logout_started BOOLEAN NOT NULL DEFAULT FALSE;

CREATE TABLE push_subscriptions (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES accounts (id),
    endpoint VARCHAR(2048) NOT NULL,
    endpoint_digest BYTEA NOT NULL UNIQUE CHECK (octet_length(endpoint_digest) = 32),
    p256dh VARCHAR(128) NOT NULL,
    auth VARCHAR(128) NOT NULL,
    -- Retained when a session expires, since a browser can receive push while signed out by expiry.
    registered_session_id UUID NOT NULL,
    revoked_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX push_subscriptions_active_account_session_idx
    ON push_subscriptions (account_id, registered_session_id) WHERE revoked_at IS NULL;
