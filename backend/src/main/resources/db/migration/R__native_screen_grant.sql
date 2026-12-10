ALTER TABLE meeting_media_peers ADD COLUMN IF NOT EXISTS screen_grant_hash BYTEA;
CREATE UNIQUE INDEX IF NOT EXISTS meeting_media_screen_grant_idx ON meeting_media_peers(screen_grant_hash)
    WHERE screen_grant_hash IS NOT NULL;
