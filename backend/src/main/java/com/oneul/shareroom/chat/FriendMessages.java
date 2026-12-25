package com.oneul.shareroom.chat;

/** Direct messages and invitation cards enter the same conversation. The caller holds its row lock. */
public final class FriendMessages {
    private FriendMessages() {}

    // Pin the first countable incoming message once per direction. Older versions only kept the
    // latest notification, so carry over that one message if still unread, never the whole archive.
    // Like a send claim, this receipt commits or rolls back with the actual message.
    public static final String INSERT = """
            WITH message(id, friendship_id, author_id, body, created_at) AS (
                VALUES (?::uuid, ?::uuid, ?::uuid, ?::text, ?::timestamptz)
            ), delivery AS (
                SELECT m.*, CASE WHEN f.sender=m.author_id THEN f.recipient ELSE f.sender END AS viewer
                FROM message m JOIN friendships f ON f.id=m.friendship_id
            ), first_delivery AS (
                INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
                SELECT d.viewer,'startFriendChatUnread',d.friendship_id,sha256(uuid_send(d.friendship_id)),
                       jsonb_build_array(coalesce(i.event_id,d.id))
                FROM delivery d
                LEFT JOIN interaction_inbox i ON i.account_id=d.viewer AND i.kind='FRIEND'
                    AND i.scope_id=d.friendship_id AND i.friendship_id=d.friendship_id
                    AND i.read_at IS NULL AND i.happened_at > now() - interval '30 days'
                ON CONFLICT (actor_id,operation,request_key) DO NOTHING
            )
            INSERT INTO friend_chat_messages AS posted (id, friendship_id, author_id, body, created_at)
            SELECT id, friendship_id, author_id, body, created_at FROM message
            """;
}
