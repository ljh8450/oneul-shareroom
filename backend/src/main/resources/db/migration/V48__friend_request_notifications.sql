ALTER TABLE interaction_inbox DROP CONSTRAINT interaction_inbox_kind_check;
ALTER TABLE interaction_inbox ADD CONSTRAINT interaction_inbox_kind_check
    CHECK (kind IN ('FRIEND','TEAM','MEETING','CHEER','FRIEND_REQUEST','FRIEND_ACCEPTED'));
CREATE INDEX interaction_by_friendship ON interaction_inbox(friendship_id) WHERE friendship_id IS NOT NULL;

-- Both the inbox and the push worker recheck the current relationship and its direction.
CREATE OR REPLACE VIEW current_interactions AS
    SELECT i.*, m.team_id, coalesce(t.name,a.display_name) AS label
    FROM interaction_inbox i
    LEFT JOIN memberships m ON m.id=i.membership_id AND m.account_id=i.account_id
        AND m.joined_at=i.joined_at AND m.revoked_at IS NULL AND i.kind IN ('TEAM','MEETING','CHEER')
    LEFT JOIN teams t ON t.id=m.team_id
    LEFT JOIN friendships f ON f.id=i.friendship_id AND f.ended_at IS NULL AND (
        (i.kind='FRIEND_REQUEST' AND f.recipient=i.account_id AND f.accepted_at IS NULL)
        OR (i.kind='FRIEND_ACCEPTED' AND f.sender=i.account_id AND f.accepted_at IS NOT NULL)
        OR (i.kind='FRIEND' AND i.account_id IN (f.sender,f.recipient) AND f.accepted_at IS NOT NULL)
    )
    LEFT JOIN accounts a ON a.id=CASE WHEN f.sender=i.account_id THEN f.recipient ELSE f.sender END
        AND a.deleted_at IS NULL
    WHERE (m.id IS NOT NULL OR a.id IS NOT NULL) AND i.happened_at > now() - interval '30 days';

CREATE FUNCTION notify_friendship_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.ended_at IS NOT NULL THEN
        -- Cancelling, declining and disconnecting also discard queued deliveries by cascade.
        DELETE FROM interaction_inbox WHERE friendship_id=NEW.id;
    ELSIF TG_OP='INSERT' THEN
        IF NEW.accepted_at IS NULL THEN
            INSERT INTO interaction_inbox(account_id,kind,scope_id,friendship_id,event_id)
            VALUES(NEW.recipient,'FRIEND_REQUEST',NEW.id,NEW.id,NEW.id);
        END IF;
    ELSIF OLD.accepted_at IS NULL AND NEW.accepted_at IS NOT NULL THEN
        DELETE FROM interaction_inbox WHERE friendship_id=NEW.id AND kind='FRIEND_REQUEST';
        INSERT INTO interaction_inbox(account_id,kind,scope_id,friendship_id,event_id)
        VALUES(NEW.sender,'FRIEND_ACCEPTED',NEW.id,NEW.id,NEW.id);
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER notify_friendship AFTER INSERT OR UPDATE OF accepted_at,ended_at ON friendships
    FOR EACH ROW EXECUTE FUNCTION notify_friendship_change();

-- Show outstanding requests in the app without sending retrospective pushes on upgrade.
INSERT INTO interaction_inbox(account_id,kind,scope_id,friendship_id,event_id,happened_at)
SELECT recipient,'FRIEND_REQUEST',id,id,id,created_at FROM friendships
WHERE accepted_at IS NULL AND ended_at IS NULL AND created_at > now() - interval '30 days';
DELETE FROM interaction_push p USING interaction_inbox i
WHERE p.notice_id=i.id AND i.kind='FRIEND_REQUEST';
