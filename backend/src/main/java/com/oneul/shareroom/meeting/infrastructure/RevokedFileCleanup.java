package com.oneul.shareroom.meeting.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class RevokedFileCleanup {
    private static final Duration RETENTION = Duration.ofDays(30);
    static final int BATCH_SIZE = 16;

    private final JdbcTemplate db;
    private final Clock clock;

    RevokedFileCleanup(JdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    // Use the underlying tables: the catalog views already hide withdrawn and historical files.
    // PostgreSQL checks the reference constraints after the entire statement, including the
    // removal of the original meeting link. A competing reference can never be cascaded away.
    @Transactional(timeout = 15)
    public int purgeExpired() {
        var cutoff = Timestamp.from(clock.instant().minus(RETENTION));
        return db.update("""
                WITH candidates AS MATERIALIZED (
                    SELECT r.id
                    FROM file_assets r
                    WHERE r.root_id = r.id AND r.revoked_at <= ?
                      AND NOT EXISTS (
                          SELECT 1 FROM file_assets v
                          WHERE v.root_id = r.id AND (
                              v.revoked_at IS NULL OR v.revoked_at > ?
                              OR v.team_id IS DISTINCT FROM r.team_id
                              OR v.meeting_id IS DISTINCT FROM r.meeting_id
                              OR EXISTS (SELECT 1 FROM meeting_file_versions l
                                         WHERE l.file_id = v.id AND l.meeting_id IS DISTINCT FROM r.meeting_id)
                              OR EXISTS (SELECT 1 FROM meeting_document_sources s WHERE s.file_id = v.id)
                          )
                      )
                    ORDER BY r.revoked_at, r.id
                    LIMIT ? FOR UPDATE OF r SKIP LOCKED
                ), locked AS MATERIALIZED (
                    SELECT v.id, v.root_id, v.meeting_id, v.revoked_at
                    FROM file_assets v JOIN candidates c ON c.id = v.root_id
                    FOR UPDATE OF v SKIP LOCKED
                ), complete AS (
                    -- A busy or newly changed version must hold back its entire family.
                    SELECT l.root_id FROM locked l
                    GROUP BY l.root_id
                    HAVING count(*) = (SELECT count(*) FROM file_assets v WHERE v.root_id = l.root_id)
                       AND bool_and(l.revoked_at IS NOT NULL AND l.revoked_at <= ?)
                ), expired AS MATERIALIZED (
                    SELECT l.id, l.meeting_id FROM locked l JOIN complete c ON c.root_id = l.root_id
                ), unlink_origin AS (
                    DELETE FROM meeting_file_versions link USING expired e
                    WHERE link.file_id = e.id AND link.meeting_id = e.meeting_id
                )
                DELETE FROM file_assets f USING expired e WHERE f.id = e.id
                """, cutoff, cutoff, BATCH_SIZE, cutoff);
    }
}
