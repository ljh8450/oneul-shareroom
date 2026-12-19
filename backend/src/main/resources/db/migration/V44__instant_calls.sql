-- No meeting is created for ad hoc conversations. Re-adding a friend gives a new room.
DROP VIEW active_meeting_media_peers;
DROP INDEX meeting_media_screen_idx;
ALTER TABLE meeting_media_peers
    ALTER COLUMN meeting_id DROP NOT NULL,
    ALTER COLUMN membership_id DROP NOT NULL,
    ADD COLUMN team_room UUID REFERENCES teams ON DELETE CASCADE,
    ADD COLUMN friendship_id UUID REFERENCES friendships ON DELETE CASCADE,
    ADD COLUMN friend_account UUID REFERENCES accounts ON DELETE CASCADE,
    ADD COLUMN room_key TEXT GENERATED ALWAYS AS
      (coalesce('meeting/' || meeting_id::text, 'team/' || team_room::text, 'friend/' || friendship_id::text)) STORED,
    ADD CHECK (num_nonnulls(meeting_id, team_room, friendship_id) = 1),
    ADD CHECK ((friendship_id IS NULL) = (membership_id IS NOT NULL)),
    ADD CHECK ((friendship_id IS NULL) = (friend_account IS NULL));
CREATE UNIQUE INDEX media_room_login ON meeting_media_peers(room_key,session_primary_id);
CREATE UNIQUE INDEX meeting_media_screen_idx ON meeting_media_peers(room_key) WHERE screen;

CREATE VIEW active_meeting_media_peers AS
    SELECT p.*, coalesce(m.account_id,p.friend_account) AS account_id, s.session_id,
           coalesce(r.team_id,p.team_room) AS team_id
    FROM meeting_media_peers p
    LEFT JOIN meetings r ON r.id = p.meeting_id AND r.status IN ('SCHEDULED', 'UNSCHEDULED')
    LEFT JOIN memberships m ON m.id = p.membership_id AND m.team_id = coalesce(r.team_id,p.team_room)
        AND m.revoked_at IS NULL AND m.joined_at = p.joined_at
    LEFT JOIN friendships f ON f.id = p.friendship_id AND f.accepted_at = p.joined_at
        AND f.ended_at IS NULL AND p.friend_account IN (f.sender,f.recipient)
    JOIN spring_session s ON s.primary_id = p.session_primary_id
        AND s.principal_name = coalesce(m.account_id,p.friend_account)::text
        AND NOT s.push_logout_started AND s.expiry_time > EXTRACT(EPOCH FROM clock_timestamp()) * 1000
    WHERE p.expires_at > clock_timestamp() AND (m.id IS NOT NULL OR f.id IS NOT NULL);
