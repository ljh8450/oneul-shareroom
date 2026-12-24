package com.oneul.shareroom.push.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class NoticePushJobs {
    private static final Duration LIFETIME = Duration.ofDays(1);
    private static final String ACTIVE_DEVICE = """
            FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id = a.recipient_id
            JOIN notice_dispatches d ON d.id = r.dispatch_id
            JOIN memberships m ON m.id = r.membership_id AND m.revoked_at IS NULL
            JOIN push_subscriptions s ON s.id = a.subscription_id AND s.account_id = m.account_id
                AND s.revoked_at IS NULL AND s.updated_at = a.subscription_updated_at
            LEFT JOIN team_notice_publications auto ON auto.dispatch_id=r.dispatch_id
            LEFT JOIN current_team_notice_publications live ON live.dispatch_id=auto.dispatch_id
            WHERE a.id = ? AND a.status = 'SENDING' AND (auto.dispatch_id IS NULL OR live.expires_at>?)
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    NoticePushJobs(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
    }

    @Transactional
    public Optional<UUID> claim() {
        Instant now = clock.instant();
        jdbc.update("""
                UPDATE notice_delivery_attempts SET status = 'UNKNOWN', finished_at = ?, error_code = 'NO_RECORDED_RESPONSE'
                WHERE status = 'SENDING' AND attempted_at < ?
                """, Timestamp.from(now), Timestamp.from(now.minusSeconds(60)));
        jdbc.update("""
                UPDATE notice_delivery_attempts SET status = 'FAILED', finished_at = ?, error_code = 'NOTICE_EXPIRED'
                WHERE status = 'PENDING' AND queued_at <= ?
                """, Timestamp.from(now), Timestamp.from(now.minus(LIFETIME)));
        jdbc.update("""
                UPDATE notice_delivery_attempts a SET status='CANCELED',finished_at=?,error_code='BASIC_REMINDER_ACCEPTED'
                FROM team_notice_basic_deliveries b WHERE a.id=b.id AND b.status='ACCEPTED' AND a.status='PENDING'
                """,Timestamp.from(now));
        return jdbc.queryForList("""
                UPDATE notice_delivery_attempts SET status = 'SENDING', attempted_at = ?,
                    attempt_count = attempt_count + 1 WHERE id = (
                    SELECT a.id FROM notice_delivery_attempts a WHERE a.status = 'PENDING'
                    AND NOT EXISTS (SELECT 1 FROM team_notice_basic_deliveries b
                        WHERE b.id=a.id AND b.status IN ('PENDING','SENDING','ACCEPTED'))
                    ORDER BY queued_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                ) RETURNING id
                """, UUID.class, Timestamp.from(now)).stream().findFirst();
    }

    public Optional<Delivery> device(UUID id) {
        return jdbc.query("""
                SELECT r.id, least(a.queued_at + interval '1 day', live.expires_at) AS expires_at,
                    coalesce(auto.kind, d.kind) AS kind, CASE WHEN auto.kind='ROLE' THEN m.role END AS role,
                    s.endpoint, s.p256dh, s.auth
                """ + ACTIVE_DEVICE,
                (row, index) -> new Delivery(row.getObject("id", UUID.class),
                        row.getTimestamp("expires_at").toInstant(), row.getString("kind"), row.getString("role"),
                        new WebPushSender.Subscription(row.getString("endpoint"), row.getString("p256dh"),
                                row.getString("auth"))), id, Timestamp.from(clock.instant())).stream().findFirst();
    }

    public boolean authorized(UUID id, String role) {
        if (role == null) return authorized(id);
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 " + ACTIVE_DEVICE + " AND m.role=?)",
                Boolean.class, id, Timestamp.from(clock.instant()), role));
    }

    public boolean authorized(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 " + ACTIVE_DEVICE + ")", Boolean.class, id, Timestamp.from(clock.instant())));
    }

    public void finish(UUID id, Status status, String error) {
        jdbc.update("""
                UPDATE notice_delivery_attempts SET status = ?, finished_at = ?, error_code = ?
                WHERE id = ? AND status = 'SENDING'
                """, status.name(), Timestamp.from(clock.instant()), error, id);
    }

    public enum Status { ACCEPTED, FAILED, CANCELED, UNKNOWN }
    public record Delivery(UUID recipientId, Instant expiresAt, String kind, String role, WebPushSender.Subscription subscription) {
        // Automated publications share DIRECT dispatches. Use their source kind, never the private title or body.
        public PushMessage message() {
            return switch (kind) {
                case "TEAM" -> PushMessage.TEAM_NOTICE;
                case "DIRECT" -> PushMessage.DIRECT_NOTICE;
                case "ABSENT_MINUTES" -> PushMessage.MEETING_MINUTES;
                case "SCHEDULE" -> PushMessage.MEETING_SCHEDULE;
                case "PREPARATION" -> PushMessage.MEETING_PREPARATION;
                case "MINUTES" -> PushMessage.MINUTES_ASSIGNMENT;
                case "ROLE" -> "LEADER".equals(role) ? PushMessage.LEADER_PREP : PushMessage.MEMBER_PREP;
                default -> throw new IllegalStateException("Unknown notice kind");
            };
        }
    }
}
