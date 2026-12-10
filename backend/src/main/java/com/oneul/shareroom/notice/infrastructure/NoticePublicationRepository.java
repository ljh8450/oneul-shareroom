package com.oneul.shareroom.notice.infrastructure;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class NoticePublicationRepository {
    private final JdbcTemplate jdbc;

    NoticePublicationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void publish(UUID id, UUID teamId, Instant now) {
        jdbc.update("""
                WITH new_recipients AS (
                    INSERT INTO notice_recipients (team_id, dispatch_id, membership_id, created_at)
                    SELECT d.team_id, d.id, m.id, ? FROM notice_dispatches d
                    JOIN memberships m ON m.team_id = d.team_id AND m.revoked_at IS NULL
                    WHERE d.id = ? AND d.team_id = ? AND (
                        d.kind = 'TEAM'
                        OR (d.kind = 'DIRECT' AND EXISTS (SELECT 1 FROM notice_targets t
                            WHERE t.dispatch_id = d.id AND t.membership_id = m.id))
                        OR (d.kind = 'ABSENT_MINUTES' AND EXISTS (SELECT 1 FROM meeting_attendance a
                            WHERE a.meeting_id = d.meeting_id AND a.membership_id = m.id AND a.status = 'ABSENT'))
                    ) ON CONFLICT (dispatch_id, membership_id) DO NOTHING RETURNING id, membership_id
                )
                INSERT INTO notice_delivery_attempts (recipient_id, subscription_id, subscription_updated_at, queued_at)
                SELECT r.id, s.id, s.updated_at, ? FROM new_recipients r JOIN memberships m ON m.id = r.membership_id
                JOIN push_subscriptions s ON s.account_id = m.account_id AND s.revoked_at IS NULL
                """, Timestamp.from(now), id, teamId, Timestamp.from(now));
        jdbc.update("UPDATE notice_dispatches SET status = 'PUBLISHED' WHERE id = ?", id);
    }
}
