package com.oneul.shareroom.auth.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.support.lob.DefaultLobHandler;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.stereotype.Component;

/**
 * Read the authoritative session, expiry and current attribute fingerprints on every request.
 * Only serialized bytes may be reused. Spring still deserializes a fresh object per session read.
 * No schema or write-format change. The index/principal queries still return the original bytes.
 */
@Component
@ConditionalOnProperty(name = "shareroom.session.compact", matchIfMissing = true)
@SuppressWarnings({"deprecation", "removal"})
final class SessionAttributeReads implements SessionRepositoryCustomizer<JdbcIndexedSessionRepository> {
    // A typical sign-in carries 47, 205 and 3795 byte values. Keep tiny values inline
    // and verify the current digest even for the medium-sized CSRF attribute. Two
    // cache entries per warm session fit the same bounded cache as the large one.
    private static final String LOOKUP = """
            SELECT s.primary_id, s.session_id, s.creation_time, s.last_access_time, s.max_inactive_interval,
                   a.attribute_name,
                   CASE WHEN octet_length(a.attribute_bytes) <= 64 THEN a.attribute_bytes END AS attribute_bytes,
                   CASE WHEN octet_length(a.attribute_bytes) > 64 THEN sha256(a.attribute_bytes) END AS fingerprint
            FROM %TABLE_NAME% s LEFT JOIN %TABLE_NAME%_ATTRIBUTES a ON a.session_primary_id = s.primary_id
            WHERE s.session_id = ?
            """;
    private final Attributes attributes = new Attributes();

    @Scheduled(fixedDelay = 60_000)
    void expire() {
        attributes.prune();
    }

    @Override
    public void customize(JdbcIndexedSessionRepository sessions) {
        sessions.setGetSessionQuery(LOOKUP);
        sessions.setLobHandler(attributes);
    }

    private record Key(String session, String attribute, String fingerprint) {}
    private record Value(byte[] bytes, long at) {}

    private static final class Attributes extends DefaultLobHandler {
        private static final long TTL = Duration.ofMinutes(20).toNanos();
        private final LinkedHashMap<Key, Value> recent = new LinkedHashMap<>();

        private void prune() {
            synchronized (recent) {
                long now = System.nanoTime();
                while (!recent.isEmpty() && now - recent.firstEntry().getValue().at() >= TTL) recent.pollFirstEntry();
            }
        }

        @Override
        public byte[] getBlobAsBytes(ResultSet row, int column) throws SQLException {
            byte[] inline = super.getBlobAsBytes(row, column);
            if (inline != null) return inline;
            byte[] fingerprint = row.getBytes("fingerprint");
            if (fingerprint == null) return null;
            Key key = new Key(row.getString("PRIMARY_ID"), row.getString("ATTRIBUTE_NAME"),
                    HexFormat.of().formatHex(fingerprint));
            synchronized (recent) {
                prune();
                Value hit = recent.get(key);
                if (hit != null) return hit.bytes().clone();
            }
            // Reuse the same connection. Never wait for a second pool slot or hold a lock during I/O.
            try (var query = row.getStatement().getConnection().prepareStatement("""
                    SELECT a.attribute_bytes FROM spring_session_attributes a
                    JOIN spring_session s ON s.primary_id = a.session_primary_id
                    WHERE s.primary_id = ? AND s.session_id = ? AND a.attribute_name = ?
                      AND sha256(a.attribute_bytes) = ?
                    """)) {
                query.setString(1, key.session());
                query.setString(2, row.getString("SESSION_ID"));
                query.setString(3, key.attribute());
                query.setBytes(4, fingerprint);
                try (var result = query.executeQuery()) {
                    if (!result.next()) return null; // session changed or revoked in between
                    byte[] bytes = result.getBytes(1);
                    if (bytes.length <= 16384) synchronized (recent) {
                        recent.remove(key);
                        if (recent.size() >= 512) recent.pollFirstEntry();
                        recent.put(key, new Value(bytes.clone(), System.nanoTime()));
                    }
                    return bytes;
                }
            }
        }
    }
}
