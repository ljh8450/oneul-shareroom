package com.oneul.shareroom.push.application;

import java.time.Instant;
import java.util.UUID;

import com.oneul.shareroom.push.infrastructure.WebPushSender;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name="shareroom.push.worker.enabled", havingValue="true")
public class InteractionPushWorker {
    private final JdbcTemplate db;
    private final WebPushSender sender;

    public InteractionPushWorker(JdbcTemplate db, WebPushSender sender) {
        this.db = db;
        this.sender = sender;
    }

    record Delivery(UUID notice, UUID event, UUID device, int attempts, Instant expires, WebPushSender.Subscription subscription) {}

    private static final String ACTIVE = """
            JOIN current_interactions i ON i.id=p.notice_id AND i.event_id=p.event_id
            JOIN push_subscriptions s ON s.id=p.subscription_id AND s.account_id=i.account_id
                 AND s.updated_at=p.registered_at AND s.revoked_at IS NULL
            WHERE i.read_at IS NULL AND i.happened_at > now() - interval '1 day'
            """;

    @Scheduled(fixedDelay=2000)
    public void poll() {
        try {
            // Keep a short lease until each delivery is acknowledged. A stopped worker must
            // not silently drop every remaining notification it had selected in this batch.
            var batch = db.query("""
                    WITH eligible AS (
                        SELECT p.notice_id,p.subscription_id FROM interaction_push p
                    """ + ACTIVE + """
                          AND p.pending AND p.ready_at<=now() AND p.attempts < 4
                        ORDER BY p.ready_at,p.notice_id,p.subscription_id LIMIT 12 FOR UPDATE OF p SKIP LOCKED
                    ), claimed AS (
                        UPDATE interaction_push q SET ready_at=now()+interval '2 minutes',attempts=attempts+1
                        FROM eligible e WHERE q.notice_id=e.notice_id AND q.subscription_id=e.subscription_id
                        RETURNING q.*)
                    SELECT p.notice_id,p.event_id,p.subscription_id,i.happened_at + interval '1 day',
                           s.endpoint,s.p256dh,s.auth,p.attempts FROM claimed p
                    """ + ACTIVE, (r,n) -> new Delivery(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                    r.getObject(3,UUID.class),r.getInt(8),r.getTimestamp(4).toInstant(),
                    new WebPushSender.Subscription(r.getString(5),r.getString(6),r.getString(7))));
            for (var item : batch) {
                var result = sender.sendNotice(item.subscription(), "notice-" + item.notice(), item.expires(),
                        () -> Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS (SELECT 1 FROM interaction_push p "
                                + ACTIVE + " AND p.notice_id=? AND p.event_id=? AND p.subscription_id=? AND p.pending AND p.attempts=? AND p.ready_at>now())",
                                Boolean.class,item.notice(),item.event(),item.device(),item.attempts())));
                switch (result.outcome()) {
                    case RETRY -> {
                        if (item.attempts() >= 4) break;
                        var now = Instant.now();
                        var backoff = now.plusSeconds(5L << (item.attempts() - 1));
                        var provider = ReminderWorker.retryAfter(result.retryAfter(), now);
                        var retryAt = provider.isAfter(backoff) ? provider : backoff;
                        if (retryAt.isBefore(item.expires())) {
                            db.update("""
                                    UPDATE interaction_push SET ready_at=?
                                    WHERE notice_id=? AND event_id=? AND subscription_id=? AND attempts=?
                                    """,java.sql.Timestamp.from(retryAt),item.notice(),item.event(),item.device(),item.attempts());
                            continue;
                        }
                    }
                    case GONE -> db.update("""
                            UPDATE push_subscriptions s SET revoked_at=now(),updated_at=clock_timestamp()
                            FROM interaction_push p WHERE p.subscription_id=s.id AND s.updated_at=p.registered_at
                                AND p.notice_id=? AND p.event_id=? AND s.id=? AND s.revoked_at IS NULL
                            """,item.notice(),item.event(),item.device());
                    case REJECTED -> LoggerFactory.getLogger(getClass()).warn("Interaction push rejected");
                    default -> { }
                }
                db.update("""
                        UPDATE interaction_push SET pending=false
                        WHERE notice_id=? AND event_id=? AND subscription_id=? AND attempts=?
                        """,item.notice(),item.event(),item.device(),item.attempts());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            LoggerFactory.getLogger(getClass()).warn("Interaction push failed ({})",failure.getClass().getSimpleName());
        }
    }
}
