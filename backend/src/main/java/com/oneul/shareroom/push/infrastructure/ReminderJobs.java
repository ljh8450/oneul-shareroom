package com.oneul.shareroom.push.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.push.application.MeetingReminders;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class ReminderJobs {
    private static final Duration LEASE = Duration.ofSeconds(30);
    private static final String CLAIM = """
            WITH next_job AS (
                SELECT id FROM reminder_jobs WHERE %s ORDER BY %s, id LIMIT 1 FOR UPDATE SKIP LOCKED
            )
            UPDATE reminder_jobs j SET status = 'SENDING', lease_until = ?, claim_token = ?
            FROM next_job n WHERE j.id = n.id
            RETURNING j.id
            """;

    private final JdbcTemplate jdbc;
    private final MeetingReminders reminders;
    private final Clock clock;

    ReminderJobs(JdbcTemplate jdbc, MeetingReminders reminders, Clock clock) {
        this.jdbc = jdbc;
        this.reminders = reminders;
        this.clock = clock;
    }

    public Optional<Claim> claimNext() {
        Instant now = clock.instant();
        UUID token = UUID.randomUUID();
        return claim(CLAIM.formatted("status = 'SENDING' AND lease_until <= ?", "lease_until"), now, token)
                .or(() -> claim(CLAIM.formatted("status = 'PENDING' AND ready_at <= ?", "ready_at"), now, token));
    }

    private Optional<Claim> claim(String sql, Instant now, UUID token) {
        return jdbc.queryForList(sql, UUID.class, Timestamp.from(now), Timestamp.from(now.plus(LEASE)), token)
                .stream().findFirst().map(id -> new Claim(id, token));
    }

    @Transactional
    public Optional<Delivery> beginAttempt(Claim claim) {
        Instant attemptAt = clock.instant();
        Timestamp now = Timestamp.from(attemptAt);
        // The role notice can win the race if the member enables or re-enables the
        // basic reminder after the ten-minute mark. Arbitrate per device and revision.
        String roleStatus = jdbc.queryForList("""
                SELECT a.status FROM reminder_jobs j
                JOIN meetings m ON m.id = j.meeting_id
                JOIN reminder_preferences pref ON pref.id = j.preference_id
                JOIN team_notice_publications n ON n.kind = 'ROLE' AND n.source_id = j.meeting_id
                    AND n.generation = j.schedule_revision AND n.membership_id = pref.membership_id
                JOIN notice_recipients r ON r.dispatch_id = n.dispatch_id AND r.membership_id = n.membership_id
                JOIN notice_delivery_attempts a ON a.recipient_id = r.id AND a.subscription_id = j.subscription_id
                WHERE j.id = ? AND j.claim_token = ? AND j.status = 'SENDING' AND m.starts_at > ?
                FOR UPDATE OF a
                """, String.class, claim.id(), claim.token(), now).stream().findFirst().orElse("");
        if ("SENDING".equals(roleStatus)) {
            finish(claim, Status.PENDING, "ROLE_NOTICE_IN_FLIGHT", attemptAt.plusSeconds(2), attemptAt);
            return Optional.empty();
        }
        if ("ACCEPTED".equals(roleStatus) || "UNKNOWN".equals(roleStatus)) {
            finish(claim, Status.CANCELED, "ROLE_NOTICE_" + roleStatus, null, attemptAt);
            return Optional.empty();
        }
        var delivery = jdbc.query("""
                UPDATE reminder_jobs j SET attempt_count = attempt_count + 1
                FROM reminder_preferences p
                JOIN meetings m ON m.id = p.meeting_id
                JOIN memberships ms ON ms.id = p.membership_id
                JOIN push_subscriptions s ON s.account_id = p.account_id
                WHERE j.id = ? AND j.claim_token = ? AND j.status = 'SENDING' AND j.lease_until > ?
                    AND j.preference_id = p.id AND j.subscription_id = s.id
                    AND m.status = 'SCHEDULED' AND m.starts_at > ? AND m.schedule_revision = j.schedule_revision
                    AND p.enabled AND ms.revoked_at IS NULL AND s.revoked_at IS NULL
                RETURNING j.account_id, j.subscription_id, p.team_id, j.meeting_id, j.schedule_revision,
                          m.starts_at, s.endpoint, s.p256dh, s.auth, s.updated_at, j.attempt_count
                """, (row, index) -> new Delivery(row.getObject("account_id", UUID.class),
                row.getObject("subscription_id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), row.getInt("schedule_revision"),
                row.getTimestamp("starts_at").toInstant(), row.getString("endpoint"), row.getString("p256dh"),
                row.getString("auth"), row.getTimestamp("updated_at").toInstant(), row.getInt("attempt_count")),
                claim.id(), claim.token(), now, now).stream().findFirst();
        if (delivery.isEmpty()) {
            jdbc.update("""
                    UPDATE reminder_jobs j
                    SET status = CASE WHEN m.starts_at <= ? THEN 'EXPIRED' ELSE 'CANCELED' END,
                        last_error_code = CASE WHEN m.starts_at <= ? THEN 'MEETING_STARTED' ELSE 'NO_LONGER_ELIGIBLE' END,
                        lease_until = NULL, claim_token = NULL, retry_after = NULL
                    FROM meetings m
                    WHERE m.id = j.meeting_id AND j.id = ? AND j.claim_token = ?
                        AND j.status = 'SENDING' AND j.lease_until > ?
                    """, now, now, claim.id(), claim.token(), now);
        }
        return delivery;
    }

    public String preparationRole(Delivery delivery) {
        return jdbc.queryForList("""
                SELECT a.role FROM team_notice_audience a JOIN meetings m ON m.team_id=a.team_id
                WHERE a.role_on AND a.account_id=? AND m.id=? AND m.schedule_revision=? AND m.status='SCHEDULED'
                """,String.class,delivery.accountId(),delivery.meetingId(),delivery.revision()).stream().findFirst().orElse(null);
    }

    public boolean holdsLease(Claim claim) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM reminder_jobs
                    WHERE id = ? AND claim_token = ? AND status = 'SENDING' AND lease_until > ?
                )
                """, Boolean.class, claim.id(), claim.token(), Timestamp.from(clock.instant())));
    }

    public boolean finish(Claim claim, Status status, String error, Instant retryAfter, Instant now) {
        Timestamp time = Timestamp.from(now);
        return jdbc.update("""
                UPDATE reminder_jobs
                SET status = ?, last_error_code = ?, retry_after = ?, provider_accepted_at = ?,
                    lease_until = NULL, claim_token = NULL
                WHERE id = ? AND claim_token = ? AND status = 'SENDING' AND lease_until > ?
                """, status.name(), error, retryAfter == null ? null : Timestamp.from(retryAfter),
                status == Status.ACCEPTED ? time : null, claim.id(), claim.token(), time) == 1;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void expireSubscription(Claim claim, Delivery delivery, String error) {
        reminders.lockAccount(delivery.accountId());
        Instant now = clock.instant();
        var current = jdbc.queryForList("""
                SELECT updated_at FROM push_subscriptions WHERE id = ? AND revoked_at IS NULL
                """, Timestamp.class, delivery.subscriptionId());
        if (current.isEmpty()) {
            finish(claim, Status.CANCELED, "NO_LONGER_ELIGIBLE", null, now);
        } else if (!current.getFirst().toInstant().equals(delivery.subscriptionUpdatedAt())) {
            // A fresh registration may have replaced the credentials while the old request was in flight.
            boolean beforeStart = now.isBefore(delivery.startsAt());
            finish(claim, beforeStart ? Status.PENDING : Status.EXPIRED, "SUBSCRIPTION_REFRESHED",
                    beforeStart ? now : null, now);
        } else if (finish(claim, Status.FAILED, error, null, now)) {
            jdbc.update("UPDATE push_subscriptions SET revoked_at = ?, updated_at = ? WHERE id = ?",
                    Timestamp.from(now), Timestamp.from(now), delivery.subscriptionId());
            reminders.cancelForSubscriptions(List.of(delivery.subscriptionId()));
        }
    }

    public enum Status { PENDING, ACCEPTED, CANCELED, EXPIRED, FAILED }

    public record Claim(UUID id, UUID token) {
    }

    public record Delivery(UUID accountId, UUID subscriptionId, UUID teamId, UUID meetingId, int revision,
            Instant startsAt, String endpoint, String p256dh, String auth, Instant subscriptionUpdatedAt,
            int attemptCount) {
        @Override
        public String toString() {
            return "Delivery[subscriptionId=" + subscriptionId + ", meetingId=" + meetingId + "]";
        }
    }
}
