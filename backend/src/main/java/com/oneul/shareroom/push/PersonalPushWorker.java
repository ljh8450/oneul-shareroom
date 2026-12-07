package com.oneul.shareroom.push;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
class PersonalPushWorker {
    private static final String DEVICES = """
            FROM personal_reminder_schedule r JOIN push_subscriptions s ON s.account_id=r.owner_id AND s.revoked_at IS NULL
            LEFT JOIN personal_reminder_deliveries d ON (d.reminder_id,d.subscription_id,d.due_at)=(r.id,s.id,r.remind_at)
            WHERE r.enabled AND r.remind_at<=? AND r.remind_at>?
            """;
    private static final String AVAILABLE = " AND (d.outcome IS NULL OR (d.outcome IN ('RETRY','PREPARING') AND d.retry_at<=?))";
    private static final String KEY = " WHERE reminder_id=? AND subscription_id=? AND due_at=?";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeetingReminders locks;
    private final WebPushSender sender;

    PersonalPushWorker(JdbcTemplate jdbc, TransactionTemplate tx, Clock clock, MeetingReminders locks, WebPushSender sender) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
        this.locks = locks;
        this.sender = sender;
    }

    private record Job(UUID owner, UUID reminder, UUID subscription, Timestamp due) {}
    private record Claim(WebPushSender.Subscription device, Timestamp deviceVersion, Timestamp leaseEnd) {}

    @Scheduled(fixedDelay = 5000)
    void poll() {
        Instant now = clock.instant();
        var jobs = jdbc.query("SELECT r.owner_id,r.id,s.id,r.remind_at " + DEVICES + AVAILABLE
                        + " ORDER BY r.remind_at,r.id,s.id LIMIT 20",
                (r, n) -> new Job(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                        r.getObject(3, UUID.class), r.getTimestamp(4)),
                Timestamp.from(now), Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now));
        for (var job : jobs) {
            if (Thread.currentThread().isInterrupted()) return;
            var claim = tx.execute(status -> claim(job));
            if (claim == null) continue;
            try {
                var result = sender.sendPersonal(claim.device(), job.reminder(), job.due().toInstant().plusSeconds(3600),
                        () -> Boolean.TRUE.equals(tx.execute(status -> authorize(job, claim))));
                if (result.outcome() != WebPushSender.Outcome.CLAIM_LOST) {
                    tx.executeWithoutResult(status -> finish(job, claim, result));
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private Claim claim(Job job) {
        locks.lockAccount(job.owner());
        Instant now = clock.instant();
        var leaseEnd = Timestamp.from(now.plusSeconds(60).truncatedTo(ChronoUnit.MICROS));
        var claims = jdbc.query("SELECT s.endpoint,s.p256dh,s.auth,s.updated_at " + DEVICES + AVAILABLE
                        + " AND r.id=? AND s.id=? AND r.remind_at=?",
                (r, n) -> new Claim(new WebPushSender.Subscription(r.getString(1), r.getString(2), r.getString(3)),
                        r.getTimestamp(4), leaseEnd),
                Timestamp.from(now), Timestamp.from(now.minusSeconds(3600)), Timestamp.from(now),
                job.reminder(), job.subscription(), job.due());
        if (claims.isEmpty()) return null;
        jdbc.update("""
                INSERT INTO personal_reminder_deliveries(reminder_id,subscription_id,due_at,outcome,retry_at)
                VALUES(?,?,?,'PREPARING',?) ON CONFLICT(reminder_id,subscription_id,due_at)
                DO UPDATE SET outcome='PREPARING',retry_at=excluded.retry_at
                """, job.reminder(), job.subscription(), job.due(), leaseEnd);
        return claims.getFirst();
    }

    private boolean authorize(Job job, Claim claim) {
        locks.lockAccount(job.owner());
        Instant now = clock.instant();
        // Keep the lease timestamp as a fencing value through finalization. UNKNOWN is never eligible for replay.
        return jdbc.update("UPDATE personal_reminder_deliveries SET outcome='UNKNOWN'" + KEY
                        + " AND outcome='PREPARING' AND retry_at=? AND retry_at>? AND EXISTS (SELECT 1 " + DEVICES
                        + " AND r.id=? AND s.id=? AND r.remind_at=? AND s.updated_at=?)",
                job.reminder(), job.subscription(), job.due(), claim.leaseEnd(), Timestamp.from(now),
                Timestamp.from(now), Timestamp.from(now.minusSeconds(3600)), job.reminder(), job.subscription(),
                job.due(), claim.deviceVersion()) == 1;
    }

    private void finish(Job job, Claim claim, WebPushSender.Result result) {
        locks.lockAccount(job.owner());
        String outcome = "NETWORK_ERROR".equals(result.error()) ? "UNKNOWN" : result.outcome().name();
        Timestamp retryAt = outcome.equals("RETRY") ? Timestamp.from(clock.instant().plusSeconds(60)) : null;
        int finished = jdbc.update("UPDATE personal_reminder_deliveries SET outcome=?,retry_at=?" + KEY
                        + " AND retry_at=? AND outcome IN ('PREPARING','UNKNOWN')",
                outcome, retryAt, job.reminder(), job.subscription(), job.due(), claim.leaseEnd());
        if (finished == 1 && result.outcome() == WebPushSender.Outcome.GONE) {
            jdbc.update("""
                    UPDATE push_subscriptions SET revoked_at=CURRENT_TIMESTAMP,updated_at=clock_timestamp()
                    WHERE id=? AND account_id=? AND updated_at=? AND revoked_at IS NULL
                    """, job.subscription(), job.owner(), claim.deviceVersion());
        }
    }
}
