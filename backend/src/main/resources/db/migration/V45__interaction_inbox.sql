-- Keep the most recent activity per conversation. No message body or attachment is copied.
CREATE TABLE interaction_inbox (
    id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id UUID NOT NULL REFERENCES accounts ON DELETE CASCADE,
    kind TEXT NOT NULL CHECK(kind IN ('FRIEND','TEAM','MEETING','CHEER')),
    scope_id UUID NOT NULL,
    membership_id UUID REFERENCES memberships ON DELETE CASCADE,
    joined_at TIMESTAMPTZ,
    friendship_id UUID REFERENCES friendships ON DELETE CASCADE,
    event_id UUID NOT NULL,
    happened_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    read_at TIMESTAMPTZ,
    UNIQUE(account_id,kind,scope_id)
);
CREATE INDEX interaction_latest ON interaction_inbox(account_id,happened_at DESC);

CREATE VIEW current_interactions AS
    SELECT i.*, m.team_id, coalesce(t.name,a.display_name) AS label
    FROM interaction_inbox i
    LEFT JOIN memberships m ON m.id=i.membership_id AND m.account_id=i.account_id
        AND m.joined_at=i.joined_at AND m.revoked_at IS NULL
    LEFT JOIN teams t ON t.id=m.team_id
    LEFT JOIN friendships f ON f.id=i.friendship_id AND i.account_id IN (f.sender,f.recipient)
        AND f.ended_at IS NULL AND f.accepted_at IS NOT NULL
    LEFT JOIN accounts a ON a.id=CASE WHEN f.sender=i.account_id THEN f.recipient ELSE f.sender END
        AND a.deleted_at IS NULL
    WHERE (m.id IS NOT NULL OR a.id IS NOT NULL) AND i.happened_at > now() - interval '30 days';

CREATE TABLE interaction_push (
    notice_id UUID REFERENCES interaction_inbox ON DELETE CASCADE,
    subscription_id UUID REFERENCES push_subscriptions ON DELETE CASCADE,
    registered_at TIMESTAMPTZ NOT NULL,
    event_id UUID NOT NULL,
    pending BOOLEAN NOT NULL DEFAULT true,
    attempts INTEGER NOT NULL DEFAULT 0,
    ready_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    PRIMARY KEY(notice_id,subscription_id)
);
CREATE INDEX interaction_pending ON interaction_push(ready_at,notice_id) WHERE pending;

CREATE FUNCTION queue_interaction_push() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO interaction_push(notice_id,subscription_id,registered_at,event_id)
    SELECT NEW.id,s.id,s.updated_at,NEW.event_id FROM push_subscriptions s
    WHERE s.account_id=NEW.account_id AND s.revoked_at IS NULL
    ON CONFLICT(notice_id,subscription_id) DO UPDATE SET
       event_id=excluded.event_id,registered_at=excluded.registered_at,pending=true,attempts=0,ready_at=now();
    RETURN NEW;
END;
$$;
CREATE TRIGGER interaction_delivery AFTER INSERT OR UPDATE OF event_id ON interaction_inbox
    FOR EACH ROW EXECUTE FUNCTION queue_interaction_push();

CREATE FUNCTION notify_interaction() RETURNS trigger LANGUAGE plpgsql AS $$
DECLARE
    team UUID;
    author UUID;
    target_member UUID;
    scope UUID;
    category TEXT := TG_ARGV[0];
BEGIN
    IF category='FRIEND' THEN
        INSERT INTO interaction_inbox(account_id,kind,scope_id,friendship_id,event_id)
        SELECT CASE WHEN f.sender=NEW.author_id THEN f.recipient ELSE f.sender END, category,f.id,f.id,NEW.id
        FROM friendships f WHERE f.id=NEW.friendship_id AND f.ended_at IS NULL AND f.accepted_at IS NOT NULL
        ON CONFLICT(account_id,kind,scope_id) DO UPDATE SET
            event_id=excluded.event_id,happened_at=excluded.happened_at,read_at=NULL;
        RETURN NEW;
    ELSIF category='CHEER' THEN
        team := NEW.recipient;
        target_member := NEW.target;
        author := NEW.author;
        scope := team;
    ELSE
        team := NEW.team_id;
        author := NEW.author_membership_id;
        IF category='MEETING' THEN scope := NEW.meeting_id; ELSE scope := team; END IF;
    END IF;
    INSERT INTO interaction_inbox(account_id,kind,scope_id,membership_id,joined_at,event_id)
    SELECT m.account_id,category,scope,m.id,m.joined_at,NEW.id
    FROM memberships m JOIN memberships sender ON sender.id=author
    WHERE m.team_id=team AND m.revoked_at IS NULL AND m.account_id<>sender.account_id
      AND (target_member IS NULL OR m.id=target_member)
    ORDER BY m.account_id
    ON CONFLICT(account_id,kind,scope_id) DO UPDATE SET
        event_id=excluded.event_id,happened_at=excluded.happened_at,read_at=NULL,
        membership_id=excluded.membership_id,joined_at=excluded.joined_at;
    RETURN NEW;
END;
$$;
CREATE TRIGGER notify_friend_chat AFTER INSERT ON friend_chat_messages FOR EACH ROW EXECUTE FUNCTION notify_interaction('FRIEND');
CREATE TRIGGER notify_team_chat AFTER INSERT ON team_chat_messages FOR EACH ROW EXECUTE FUNCTION notify_interaction('TEAM');
CREATE TRIGGER notify_meeting_chat AFTER INSERT ON meeting_chat_messages FOR EACH ROW EXECUTE FUNCTION notify_interaction('MEETING');
CREATE TRIGGER notify_cheer AFTER INSERT ON team_cheers FOR EACH ROW EXECUTE FUNCTION notify_interaction('CHEER');
