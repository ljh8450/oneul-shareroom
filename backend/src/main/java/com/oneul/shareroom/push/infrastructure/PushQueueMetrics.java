package com.oneul.shareroom.push.infrastructure;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@Profile("metrics")
@EnableScheduling
class PushQueueMetrics {
    private static final List<String> QUEUES = List.of("meeting", "personal", "notice_dispatch", "notice_delivery", "interaction");
    private static final long EXPIRED_REFRESH_MS = 300_000;
    private static final String EXPIRED_PENDING = """
            SELECT count(*) FROM interaction_push p
            JOIN interaction_inbox i ON i.id=p.notice_id AND i.event_id=p.event_id
            WHERE p.pending AND p.attempts<4 AND i.read_at IS NULL
                AND i.happened_at<=now()-interval '1 day'
            """;
    private static final String ROW_COUNTS = """
            SELECT stats.*,now() AS db_now FROM (
            SELECT 'meeting' AS queue, count(*) AS pending, min(due_at) AS oldest
            FROM reminder_jobs WHERE (status='PENDING' AND ready_at<=?)
                OR (status='SENDING' AND lease_until<=?)
            UNION ALL
            SELECT 'notice_dispatch', count(*), min(deliver_at)
            FROM notice_dispatches WHERE status='PENDING' AND deliver_at<=?
            UNION ALL
            SELECT 'notice_delivery', count(*), min(queued_at)
            FROM notice_delivery_attempts WHERE status='PENDING' AND queued_at<=?
            UNION ALL
            SELECT 'personal', count(*), min(r.remind_at)
            """ + PersonalPushJobs.DEVICES + PersonalPushJobs.AVAILABLE + """

            UNION ALL
            SELECT 'interaction',count(*),min(i.happened_at)
            FROM interaction_push p
            JOIN current_interactions i ON i.id=p.notice_id AND i.event_id=p.event_id
            JOIN push_subscriptions s ON s.id=p.subscription_id AND s.account_id=i.account_id
                AND s.updated_at=p.registered_at AND s.revoked_at IS NULL
            WHERE i.read_at IS NULL AND i.happened_at>now()-interval '1 day'
                AND p.pending AND p.ready_at<=now() AND p.attempts<4
            UNION ALL
            SELECT 'unconfirmed',count(*),min(i.happened_at)
            FROM interaction_push p JOIN interaction_inbox i ON i.id=p.notice_id AND i.event_id=p.event_id
            WHERE (NOT p.pending AND p.ready_at='infinity')
               OR (p.pending AND p.attempts>=4 AND p.ready_at<=now())
            UNION ALL
            SELECT 'no_device',count(*),min(i.happened_at)
            FROM current_interactions i
            WHERE i.read_at IS NULL AND i.happened_at>now()-interval '1 day'
                AND NOT EXISTS (SELECT 1 FROM push_subscriptions s
                    WHERE s.account_id=i.account_id AND s.revoked_at IS NULL)
            UNION ALL
            SELECT 'ai',count(*),min(created_at)
            FROM ai_jobs WHERE status='PENDING' OR (status='RUNNING' AND leased_at<now()-interval '3 minutes')
            ) stats
            """;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration maxAge;
    private volatile Snapshot snapshot = new Snapshot(Instant.MIN, Map.of());
    private volatile Expired expired = new Expired(Instant.MIN, Double.NaN);

    PushQueueMetrics(JdbcTemplate jdbc, Clock clock, MeterRegistry registry,
            @Value("${shareroom.metrics.push-refresh-ms:30000}") long refreshMillis) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.maxAge = Duration.ofMillis(refreshMillis).multipliedBy(2);
        for (String queue : QUEUES) {
            Gauge.builder("shareroom.push.backlog", this, metrics -> metrics.sample(queue).pending())
                    .tag("queue", queue).description("Due push work by queue").register(registry);
            Gauge.builder("shareroom.push.oldest.delay", this, metrics -> metrics.sample(queue).delay())
                    .tag("queue", queue).baseUnit("seconds").description("Age of oldest due push work").register(registry);
        }
        Gauge.builder("shareroom.ai.backlog", this, metrics -> metrics.sample("ai").pending())
                .description("AI jobs awaiting a worker, including expired leases").register(registry);
        Gauge.builder("shareroom.ai.oldest.delay", this, metrics -> metrics.sample("ai").delay())
                .baseUnit("seconds").description("Age of oldest claimable AI job").register(registry);
        Gauge.builder("shareroom.push.interaction.unconfirmed", this, metrics -> metrics.sample("unconfirmed").pending())
                .description("In-flight or unconfirmed interaction deliveries, including exhausted leases").register(registry);
        Gauge.builder("shareroom.push.interaction.no.device", this, metrics -> metrics.sample("no_device").pending())
                .description("Unread interactions within delivery window without an active device").register(registry);
        Gauge.builder("shareroom.push.interaction.expired.pending", this, PushQueueMetrics::expiredPending)
                .description("Unread device rows left pending past the delivery window before retry exhaustion")
                .register(registry);
    }

    // Historical rows are not actionable backlog. Keep their read-only count off the 30 s hot path
    // and out of the scrape request. Do not update queue state while observing a long outage.
    @Scheduled(fixedDelay = EXPIRED_REFRESH_MS)
    void refreshExpired() {
        Instant at = clock.instant();
        try {
            long rows = jdbc.query(EXPIRED_PENDING, statement -> statement.setQueryTimeout(2),
                    result -> result.next() ? result.getLong(1) : 0L);
            expired = new Expired(at, rows);
        } catch (DataAccessException failure) {
            expired = new Expired(at, Double.NaN);
            LoggerFactory.getLogger(PushQueueMetrics.class).warn("Expired delivery count unavailable ({})",
                    failure.getClass().getSimpleName());
        }
    }

    private double expiredPending() {
        Expired current = expired;
        return current.at().isBefore(clock.instant().minusMillis(2 * EXPIRED_REFRESH_MS))
                ? Double.NaN : current.count();
    }

    @Scheduled(fixedDelayString = "${shareroom.metrics.push-refresh-ms:30000}")
    void refresh() {
        Instant now = clock.instant();
        Timestamp at = Timestamp.from(now);
        try {
            Map<String, Sample> samples = jdbc.query(ROW_COUNTS, rows -> {
                var next = new java.util.HashMap<String, Sample>();
                while (rows.next()) {
                    Timestamp oldest = rows.getTimestamp("oldest");
                    String queue = rows.getString("queue");
                    Instant reference = switch (queue) {
                        case "ai", "interaction", "unconfirmed", "no_device" -> rows.getTimestamp("db_now").toInstant();
                        default -> now;
                    };
                    double age = oldest == null ? 0 : Math.max(0, Duration.between(oldest.toInstant(), reference).toMillis() / 1000.0);
                    next.put(queue, new Sample(rows.getLong("pending"), age));
                }
                return Map.copyOf(next);
            }, at, at, at, at, at, Timestamp.from(now.minusSeconds(3600)), at);
            snapshot = new Snapshot(now, samples);
        } catch (DataAccessException failure) {
            snapshot = new Snapshot(now, Map.of());
            LoggerFactory.getLogger(PushQueueMetrics.class).warn("Push queue metrics unavailable ({})",
                    failure.getClass().getSimpleName());
        }
    }

    private Sample sample(String queue) {
        Snapshot current = snapshot;
        if (current.sampledAt().isBefore(clock.instant().minus(maxAge))) return Sample.MISSING;
        return current.samples().getOrDefault(queue, Sample.MISSING);
    }

    private record Snapshot(Instant sampledAt, Map<String, Sample> samples) {}

    private record Expired(Instant at, double count) {}

    private record Sample(double pending, double delay) {
        private static final Sample MISSING = new Sample(Double.NaN, Double.NaN);
    }
}
