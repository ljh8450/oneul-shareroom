package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.time.Instant;
import java.util.Optional;

import com.oneul.shareroom.ai.application.AiWorker;
import com.oneul.shareroom.notice.infrastructure.NoticeSchedule;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One fresh advisory read for delivery and idle worker queues. The original
 * publishers and workers still claim, lock and authorize every delivery. */
@Component
public class DeliverySchedule {
    private final JdbcTemplate db;
    private final Clock clock;
    private final Optional<NoticeSchedule> publications;
    private final Optional<PushDispatcher> push;
    private final Optional<AiWorker> ai;

    public DeliverySchedule(JdbcTemplate db, Clock clock, Optional<NoticeSchedule> publications,
            Optional<PushDispatcher> push) {
        this(db, clock, publications, push, Optional.empty());
    }

    @Autowired
    public DeliverySchedule(JdbcTemplate db, Clock clock, Optional<NoticeSchedule> publications,
            Optional<PushDispatcher> push, Optional<AiWorker> ai) {
        this.db = db;
        this.clock = clock;
        this.publications = publications;
        this.push = push;
        this.ai = ai.filter(AiWorker::pollingEnabled);
    }

    public record Due(boolean automatic, boolean manual, boolean meeting, boolean notice,
                      boolean personal, boolean interaction, boolean ai) {}

    // The last three conditions are deliberately broader than the actual claim
    // rules. In particular a running AI lease must stay on the normal retry path.
    private static final String PROBE = """
            WITH due AS MATERIALIZED (
              SELECT EXISTS (
                SELECT 1 FROM team_notice_reservations r
                WHERE r.due_at<=t AND r.expires_at>t
                AND NOT EXISTS (SELECT 1 FROM team_notice_publications n WHERE
                    (n.kind,n.source_id,n.generation,n.membership_id)=
                    (r.kind,r.source_id,r.generation,r.membership_id))) AS automatic,
                EXISTS (SELECT 1 FROM notice_dispatches
                    WHERE status='PENDING' AND deliver_at<=t) AS manual,
                EXISTS (SELECT 1 FROM reminder_jobs
                    WHERE (status='PENDING' AND ready_at<=t)
                       OR (status='SENDING' AND lease_until<=t)) AS meeting,
                EXISTS (SELECT 1 FROM notice_delivery_attempts
                    WHERE status='PENDING'
                       OR (status='SENDING' AND attempted_at<t-interval '60 seconds')) AS notice,
                %s AS personal, %s AS interaction, %s AS ai
              FROM (SELECT to_timestamp(?) + ? * interval '1 microsecond' AS t) tick
            )
            SELECT * FROM due WHERE automatic OR manual OR meeting OR notice OR personal OR interaction OR ai
            """;

    private static String probe(boolean push, boolean ai) {
        return PROBE.formatted(
                push ? "EXISTS (SELECT 1 FROM personal_reminder_schedule WHERE enabled AND remind_at<=t AND remind_at>t-interval '1 hour')" : "false",
                push ? "EXISTS (SELECT 1 FROM interaction_push WHERE pending AND ready_at<=now() AND attempts<4)" : "false",
                ai ? "EXISTS (SELECT 1 FROM ai_jobs WHERE status IN ('PENDING','RUNNING') AND created_at>now()-interval '30 days')" : "false")
                .replaceAll("\\s+", " ").trim();
    }

    private static final String ALL = probe(true, true);
    private static final String PUSH = probe(true, false);
    private static final String AI = probe(false, true);
    private static final String NOTICES = probe(false, false);

    // Use the application's clock once. Include stale leases and all pending
    // attempts, even when the only work left is cancellation or expiry.
    public static Due readDue(JdbcTemplate db, Clock clock) {
        return readDue(db, clock, ALL);
    }

    private static Due readDue(JdbcTemplate db, Clock clock, String sql) {
        return db.query(sql, statement -> {
                    statement.setQueryTimeout(2);
                    // Binary parameters preserve the application clock and PG's
                    // microsecond rounding without transmitting a timestamp string.
                    Instant now = clock.instant();
                    statement.setLong(1, now.getEpochSecond());
                    statement.setInt(2, (now.getNano()+500)/1000);
                }, row -> {
                    if (!row.next()) return new Due(false, false, false, false, false, false, false);
                    return new Due(row.getBoolean(1), row.getBoolean(2), row.getBoolean(3), row.getBoolean(4),
                            row.getBoolean(5), row.getBoolean(6), row.getBoolean(7));
                });
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        if (push.isEmpty() && publications.isEmpty()) return;
        Due due;
        long startedAt = System.nanoTime();
        try {
            due = readDue(db, clock, push.isPresent() ? (ai.isPresent() ? ALL : PUSH)
                    : (ai.isPresent() ? AI : NOTICES));
        } catch (DataAccessException unavailable) {
            // A failed probe must not silence an independent queue. Use the
            // original, independently checked paths until the probe recovers.
            LoggerFactory.getLogger(DeliverySchedule.class).warn("Delivery readiness unavailable ({})",
                    unavailable.getClass().getSimpleName());
            due = new Due(true, true, true, true, true, true, true);
        }
        if (push.isPresent()) {
            push.get().dispatch(due.meeting(), due.notice());
            push.get().observeQueues(due.personal(), due.interaction(), startedAt);
        }
        if (ai.isPresent()) ai.get().observeQueue(due.ai(), startedAt);
        if (publications.isEmpty() || !(due.automatic() || due.manual())) return;
        try {
            publish(publications.get(), due);
        } finally {
            // The probe predates these commits. Do not wait a further second
            // to attempt a newly published notice near its expiry.
            push.ifPresent(PushDispatcher::publicationsReady);
        }
    }

    private void publish(NoticeSchedule publisher, Due due) {
        try {
            if (due.automatic()) publisher.publishAutomatic();
        } finally {
            if (due.manual()) publisher.publishDue();
        }
    }
}
