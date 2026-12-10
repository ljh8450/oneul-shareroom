-- The pilot and main have different numbered migration histories. This table does
-- not depend on their ordering. Every grant is checked against a live screen peer.
CREATE UNLOGGED TABLE IF NOT EXISTS native_screen_grants (
    peer_id UUID PRIMARY KEY,
    grant_hash BYTEA NOT NULL UNIQUE
);
