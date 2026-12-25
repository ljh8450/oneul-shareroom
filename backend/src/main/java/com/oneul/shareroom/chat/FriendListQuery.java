package com.oneul.shareroom.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** The same viewer-relative list is used for first entry and subsequent refreshes. */
public final class FriendListQuery {
    private FriendListQuery() {}

    // Count only incoming messages after the newest acknowledged sequence. An older device's
    // late receipt cannot rewind the boundary. Use the legacy inbox only before first delivery.
    public static final String SELECT = """
            SELECT f.id AS friendship_id, a.display_name AS friend_name, f.created_at,
                   CASE WHEN f.sender = me.id THEN f.sender_note ELSE f.recipient_note END AS my_note,
                   CASE WHEN f.accepted_at IS NOT NULL THEN 'FRIEND'
                        WHEN f.sender = me.id THEN 'SENT' ELSE 'RECEIVED' END AS friendship_status,
                   coalesce(unread.total,0) AS unread_messages, unread.id AS unread_through
            FROM friendships f CROSS JOIN (SELECT ?::uuid AS id) me
            JOIN accounts a ON a.id = CASE WHEN f.sender = me.id THEN f.recipient ELSE f.sender END
            LEFT JOIN write_requests start ON start.actor_id=me.id
                AND start.operation='startFriendChatUnread' AND start.request_key=f.id
            LEFT JOIN interaction_inbox legacy ON start.request_key IS NULL
                AND legacy.account_id=me.id AND legacy.kind='FRIEND'
                AND legacy.scope_id=f.id AND legacy.friendship_id=f.id AND legacy.read_at IS NULL
                AND legacy.happened_at > now() - interval '30 days'
            LEFT JOIN friend_chat_messages first_message
                ON first_message.id=coalesce((start.result_resource_ids->>0)::uuid,legacy.event_id)
                AND first_message.friendship_id=f.id AND first_message.author_id=a.id
            LEFT JOIN LATERAL (
                SELECT m.id, count(*) OVER () AS total
                FROM friend_chat_messages m
                WHERE f.accepted_at IS NOT NULL AND m.friendship_id=f.id AND m.author_id=a.id
                  AND m.sequence >= first_message.sequence
                  AND m.sequence > coalesce((
                      SELECT seen.sequence FROM friend_chat_messages seen
                      JOIN write_requests receipt ON receipt.actor_id=me.id
                          AND receipt.operation='readFriendChat' AND receipt.request_key=seen.id
                      WHERE seen.friendship_id=f.id AND seen.author_id=a.id
                        AND seen.sequence >= first_message.sequence
                      ORDER BY seen.sequence DESC LIMIT 1
                  ),0)
                ORDER BY m.sequence DESC LIMIT 1
            ) unread ON true
            WHERE (f.sender = me.id OR f.recipient = me.id) AND f.ended_at IS NULL AND a.deleted_at IS NULL
            """;
    public static final String ORDER = " ORDER BY created_at DESC, friendship_id";

    public static ChatService.Friend read(ResultSet rs) throws SQLException {
        return new ChatService.Friend(rs.getObject("friendship_id", UUID.class), rs.getString("friend_name"),
                rs.getString("my_note"), rs.getString("friendship_status"), rs.getLong("unread_messages"),
                rs.getObject("unread_through", UUID.class));
    }
}
