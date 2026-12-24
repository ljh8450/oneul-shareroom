package com.oneul.shareroom.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import org.springframework.jdbc.core.JdbcTemplate;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiRequest.boundedText;

/** History carries metadata only. Reading bytes requires access to the owning conversation. */
public record ChatFile(String name, String contentType, int size) {
    public record Upload(String name, String contentType, byte[] bytes, String checksum) {
        public String caption(String body) {
            // Multipart text fields use CRLF even when the editor counts a single newline.
            return body.isBlank() ? name : boundedText(body.replace("\r\n", "\n"), 2000);
        }
    }

    public enum Room { FRIEND, TEAM, MEETING }

    public static ChatFile metadata(ResultSet row) throws SQLException {
        String name = row.getString("file_name");
        return name == null ? null : new ChatFile(name, row.getString("content_type"), row.getInt("byte_count"));
    }

    public static String fingerprint(String body, Upload file) {
        // Null separators cannot occur in message text or a validated filename.
        return file == null ? body : body + '\0' + file.name() + '\0' + file.checksum();
    }

    public static void save(JdbcTemplate db, FileBodyCache bodies, Room room, UUID message, Upload file) {
        if (file == null) return;
        var version = UUID.randomUUID();
        db.update("""
                INSERT INTO chat_attachments
                    (file_id, friend_message_id, team_message_id, meeting_message_id, file_name, content_type, payload)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, version, room == Room.FRIEND ? message : null, room == Room.TEAM ? message : null,
                room == Room.MEETING ? message : null, file.name(), file.contentType(), file.bytes());
        bodies.uploaded(FileBodyCache.Source.valueOf(room.name()), message, version, version, file.bytes(), file.checksum());
    }

    public static FileDelivery.Content read(JdbcTemplate db, Room room, UUID scope, UUID message, UUID cachedVersion) {
        String sql = """
                SELECT f.file_id, f.file_name, f.content_type,
                       CASE WHEN f.file_id = CAST(? AS uuid) THEN NULL ELSE f.payload END
                FROM chat_attachments f
                """ + switch (room) {
            case FRIEND -> """
                    JOIN friend_chat_messages m ON m.id = f.friend_message_id
                    WHERE m.friendship_id = ? AND m.id = ?
                    """;
            case TEAM -> """
                    JOIN team_chat_messages m ON m.id = f.team_message_id
                    WHERE m.team_id = ? AND m.id = ?
                    """;
            case MEETING -> """
                    JOIN meeting_chat_messages m ON m.id = f.meeting_message_id
                    WHERE m.meeting_id = ? AND m.id = ?
                    """;
        };
        return db.query(sql, (row, index) -> new FileDelivery.Content(row.getObject(1, UUID.class),
                row.getString(2), row.getString(3), row.getBytes(4)), cachedVersion, scope, message)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }
}
