package com.oneul.shareroom.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

/** The same viewer-relative list is used for first entry and subsequent refreshes. */
public final class FriendListQuery {
    private FriendListQuery() {}

    public static final String SELECT = """
            SELECT f.id AS friendship_id, a.display_name AS friend_name, f.created_at,
                   CASE WHEN f.sender = me.id THEN f.sender_note ELSE f.recipient_note END AS my_note,
                   CASE WHEN f.accepted_at IS NOT NULL THEN 'FRIEND'
                        WHEN f.sender = me.id THEN 'SENT' ELSE 'RECEIVED' END AS friendship_status
            FROM friendships f CROSS JOIN (SELECT ?::uuid AS id) me
            JOIN accounts a ON a.id = CASE WHEN f.sender = me.id THEN f.recipient ELSE f.sender END
            WHERE (f.sender = me.id OR f.recipient = me.id) AND f.ended_at IS NULL AND a.deleted_at IS NULL
            """;
    public static final String ORDER = " ORDER BY created_at DESC, friendship_id";

    public static ChatService.Friend read(ResultSet rs) throws SQLException {
        return new ChatService.Friend(rs.getObject("friendship_id", UUID.class), rs.getString("friend_name"),
                rs.getString("my_note"), rs.getString("friendship_status"));
    }
}
