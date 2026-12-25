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
    // Spring Session 4.1.2 reads metadata from the first row per session only.
    // Explicit ordering keeps it first even for empty and multi-attribute sessions.
    private static final String LOOKUP = """
            SELECT CASE WHEN n=1 THEN primary_id END AS primary_id, session_id,
                   CASE WHEN n=1 THEN creation_time END AS creation_time,
                   CASE WHEN n=1 THEN last_access_time END AS last_access_time,
                   CASE WHEN n=1 THEN max_inactive_interval END AS max_inactive_interval,
                   attribute_name,
                   CASE WHEN octet_length(attribute_bytes) <= 64 THEN attribute_bytes END AS attribute_bytes,
                   CASE WHEN octet_length(attribute_bytes) > 64
                        THEN sha256(convert_to(primary_id::text,'UTF8') || sha256(attribute_bytes))
                   END AS fingerprint
            FROM (
              SELECT s.*, a.attribute_name, a.attribute_bytes, row_number() OVER () AS n
              FROM %TABLE_NAME% s LEFT JOIN %TABLE_NAME%_ATTRIBUTES a ON a.session_primary_id = s.primary_id
              WHERE s.session_id = ?
            ) AS attributes ORDER BY n
            """;
    private final Attributes attributes = new Attributes();

    @Scheduled(fixedDelay = 60_000)
    void expire() {
        attributes.prune();
    }

    @Override
    public void customize(JdbcIndexedSessionRepository sessions) {
        if (!"4.1.2".equals(JdbcIndexedSessionRepository.class.getPackage().getImplementationVersion())) return;
        sessions.setGetSessionQuery(LOOKUP);
        sessions.setLobHandler(attributes);
    }

    // The outer digest binds the immutable primary key and a fixed-size digest
    // of the serialized bytes. Never keep a cookie/session id as a cache key.
    private record Key(String attribute, String fingerprint) {}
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
            String sessionId = row.getString("SESSION_ID");
            Key key = new Key(row.getString("ATTRIBUTE_NAME"),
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
                    WHERE s.session_id = ? AND a.attribute_name = ?
                      AND sha256(convert_to(s.primary_id::text,'UTF8') || sha256(a.attribute_bytes)) = ?
                    """)) {
                query.setString(1, sessionId);
                query.setString(2, key.attribute());
                query.setBytes(3, fingerprint);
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
