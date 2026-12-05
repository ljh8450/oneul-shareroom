package com.oneul.shareroom.push;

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
class NoticePushJobs {
    private static final Duration LIFETIME = Duration.ofDays(1);
    private static final String ACTIVE_DEVICE = """
            FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id = a.recipient_id
            JOIN memberships m ON m.id = r.membership_id AND m.revoked_at IS NULL
            JOIN push_subscriptions s ON s.id = a.subscription_id AND s.account_id = m.account_id
                AND s.revoked_at IS NULL AND s.updated_at = a.subscription_updated_at
            WHERE a.id = ? AND a.status = 'SENDING'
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
        return jdbc.queryForList("""
                UPDATE notice_delivery_attempts SET status = 'SENDING', attempted_at = ?,
                    attempt_count = attempt_count + 1 WHERE id = (
                    SELECT id FROM notice_delivery_attempts WHERE status = 'PENDING'
                    ORDER BY queued_at, id LIMIT 1 FOR UPDATE SKIP LOCKED
                ) RETURNING id
                """, UUID.class, Timestamp.from(now)).stream().findFirst();
    }

    Optional<Delivery> device(UUID id) {
        return jdbc.query("SELECT r.id, a.queued_at, s.endpoint, s.p256dh, s.auth " + ACTIVE_DEVICE,
                (row, index) -> new Delivery(row.getObject("id", UUID.class),
                        row.getTimestamp("queued_at").toInstant().plus(LIFETIME),
                        new WebPushSender.Subscription(row.getString("endpoint"), row.getString("p256dh"),
                                row.getString("auth"))), id).stream().findFirst();
    }

    boolean authorized(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 " + ACTIVE_DEVICE + ")", Boolean.class, id));
    }

    void finish(UUID id, Status status, String error) {
        jdbc.update("""
                UPDATE notice_delivery_attempts SET status = ?, finished_at = ?, error_code = ?
                WHERE id = ? AND status = 'SENDING'
                """, status.name(), Timestamp.from(clock.instant()), error, id);
    }

    enum Status { ACCEPTED, FAILED, CANCELED }
    record Delivery(UUID recipientId, Instant expiresAt, WebPushSender.Subscription subscription) {}
}
