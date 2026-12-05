package com.oneul.shareroom.push;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.*;
import java.util.UUID;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
class PersonalPushWorker {
    private static final String DUE =
            """
            FROM personal_reminder_schedule r JOIN push_subscriptions s ON s.account_id=r.owner_id AND s.revoked_at IS NULL
            LEFT JOIN personal_reminder_deliveries d ON (d.reminder_id,d.subscription_id,d.due_at)=(r.id,s.id,r.remind_at)
            WHERE r.enabled AND r.remind_at<=? AND r.remind_at>? AND (d.outcome IS NULL OR (d.outcome='RETRY' AND d.retry_at<=?))
            """;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;
    private final MeetingReminders locks;
    private final WebPushSender sender;

    PersonalPushWorker(
            JdbcTemplate jdbc,
            TransactionTemplate tx,
            Clock clock,
            MeetingReminders locks,
            WebPushSender sender) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.clock = clock;
        this.locks = locks;
        this.sender = sender;
    }

    private record Job(UUID owner, UUID reminder, UUID subscription, Instant due) {}

    @Scheduled(fixedDelay = 5000)
    void poll() {
        Instant now = clock.instant();
        var jobs =
                jdbc.query(
                        "SELECT r.owner_id,r.id,s.id,r.remind_at "
                                + DUE
                                + " ORDER BY r.remind_at,r.id,s.id LIMIT 20",
                        (r, n) ->
                                new Job(
                                        r.getObject(1, UUID.class),
                                        r.getObject(2, UUID.class),
                                        r.getObject(3, UUID.class),
                                        r.getTimestamp(4).toInstant()),
                        Timestamp.from(now),
                        Timestamp.from(now.minusSeconds(3600)),
                        Timestamp.from(now));
        for (var job : jobs) {
            if (Thread.currentThread().isInterrupted()) return;
            tx.executeWithoutResult(status -> deliver(job));
        }
    }

    private void deliver(Job job) {
        // Share the account lock with registration, settings and logout until this bounded provider
        // request finishes.
        locks.lockAccount(job.owner());
        Instant now = clock.instant();
        var devices =
                jdbc.query(
                        "SELECT s.endpoint,s.p256dh,s.auth "
                                + DUE
                                + " AND r.id=? AND s.id=? AND r.remind_at=?",
                        (r, n) ->
                                new WebPushSender.Subscription(
                                        r.getString(1), r.getString(2), r.getString(3)),
                        Timestamp.from(now),
                        Timestamp.from(now.minusSeconds(3600)),
                        Timestamp.from(now),
                        job.reminder(),
                        job.subscription(),
                        Timestamp.from(job.due()));
        if (devices.isEmpty()) return;
        try {
            var result =
                    sender.sendPersonal(
                            devices.getFirst(),
                            job.reminder(),
                            job.due().plusSeconds(3600),
                            () ->
                                    Boolean.TRUE.equals(
                                            jdbc.queryForObject(
                                                    "SELECT EXISTS(SELECT 1 FROM"
                                                        + " personal_reminder_schedule WHERE"
                                                        + " enabled AND id=? AND remind_at=?)",
                                                    Boolean.class,
                                                    job.reminder(),
                                                    Timestamp.from(job.due()))));
            if (result.outcome() == WebPushSender.Outcome.CLAIM_LOST) return;
            jdbc.update(
                    """
                    INSERT INTO personal_reminder_deliveries VALUES(?,?,?,?,?) ON CONFLICT(reminder_id,subscription_id,due_at)
                    DO UPDATE SET outcome=EXCLUDED.outcome,retry_at=EXCLUDED.retry_at
                    """,
                    job.reminder(),
                    job.subscription(),
                    Timestamp.from(job.due()),
                    result.outcome().name(),
                    result.outcome() == WebPushSender.Outcome.RETRY
                            ? Timestamp.from(now.plusSeconds(60))
                            : null);
            if (result.outcome() == WebPushSender.Outcome.GONE)
                jdbc.update(
                        "UPDATE push_subscriptions SET revoked_at=CURRENT_TIMESTAMP WHERE id=?",
                        job.subscription());
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
