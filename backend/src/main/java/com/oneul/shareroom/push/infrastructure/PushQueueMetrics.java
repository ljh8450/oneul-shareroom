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
    private static final List<String> QUEUES = List.of("meeting", "personal", "notice_dispatch", "notice_delivery");
    private static final String ROW_COUNTS = """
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
            """ + PersonalPushJobs.DEVICES + PersonalPushJobs.AVAILABLE;

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final Duration maxAge;
    private volatile Snapshot snapshot = new Snapshot(Instant.MIN, Map.of());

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
                    double age = oldest == null ? 0 : Math.max(0, Duration.between(oldest.toInstant(), now).toMillis() / 1000.0);
                    next.put(rows.getString("queue"), new Sample(rows.getLong("pending"), age));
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

    private record Sample(double pending, double delay) {
        private static final Sample MISSING = new Sample(Double.NaN, Double.NaN);
    }
}
