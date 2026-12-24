package com.oneul.shareroom.chat;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.UUID;

/** Published inside the write transaction. Retain only text and metadata, never the upload or session. */
public record ChatPosted(ChatFile.Room kind, UUID room, Entry entry) {
    record Entry(UUID id, UUID actor, long sequence, long previous, Instant time, String body, ChatFile file) {
        ChatService.Message message(String name, boolean mine) {
            return new ChatService.Message(id, sequence, mine, name, body, time, file, null);
        }

        @Override public String toString() { return "Entry[redacted]"; }
    }

    public static ChatPosted invitation(UUID friendship) {
        return new ChatPosted(ChatFile.Room.FRIEND, friendship, null);
    }

    static Entry inserted(ResultSet row, UUID id, UUID actor, String text, ChatFile.Upload file) throws SQLException {
        var metadata = file == null ? null : new ChatFile(file.name(), file.contentType(), file.bytes().length);
        return new Entry(id, actor, row.getLong(1), row.getLong(2), row.getTimestamp(3).toInstant(), text, metadata);
    }
}
