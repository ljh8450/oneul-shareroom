package com.oneul.shareroom.push.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.Optional;

import com.oneul.shareroom.notice.infrastructure.NoticeSchedule;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** One fresh advisory read for the four one-second queues. The original
 * publishers and workers still claim, lock and authorize every delivery. */
@Component
public class DeliverySchedule {
    private final JdbcTemplate db;
    private final Clock clock;
    private final Optional<NoticeSchedule> publications;
    private final Optional<PushDispatcher> push;

    public DeliverySchedule(JdbcTemplate db, Clock clock, Optional<NoticeSchedule> publications,
            Optional<PushDispatcher> push) {
        this.db = db;
        this.clock = clock;
        this.publications = publications;
        this.push = push;
    }

    public record Due(boolean automatic, boolean manual, boolean meeting, boolean notice) {}

    // Use the application's clock once. Include stale leases and all pending
    // attempts, even when the only work left is cancellation or expiry.
    public static Due readDue(JdbcTemplate db, Clock clock) {
        return db.query("""
                SELECT EXISTS (
                    SELECT 1 FROM team_notice_reservations r
                    WHERE r.due_at <= tick.at_time AND r.expires_at > tick.at_time
                    AND NOT EXISTS (SELECT 1 FROM team_notice_publications n WHERE
                        (n.kind,n.source_id,n.generation,n.membership_id) =
                        (r.kind,r.source_id,r.generation,r.membership_id))),
                    EXISTS (SELECT 1 FROM notice_dispatches
                        WHERE status = 'PENDING' AND deliver_at <= tick.at_time),
                    EXISTS (SELECT 1 FROM reminder_jobs
                        WHERE (status = 'PENDING' AND ready_at <= tick.at_time)
                           OR (status = 'SENDING' AND lease_until <= tick.at_time)),
                    EXISTS (SELECT 1 FROM notice_delivery_attempts
                        WHERE status = 'PENDING'
                           OR (status = 'SENDING' AND attempted_at < tick.at_time - interval '60 seconds'))
                FROM (SELECT ?::timestamptz AS at_time) tick
                """, statement -> {
                    statement.setQueryTimeout(2);
                    statement.setTimestamp(1, Timestamp.from(clock.instant()));
                }, row -> {
                    if (!row.next()) return new Due(true, true, true, true);
                    return new Due(row.getBoolean(1), row.getBoolean(2), row.getBoolean(3), row.getBoolean(4));
                });
    }

    @Scheduled(fixedDelay = 1000)
    public void tick() {
        if (push.isEmpty() && publications.isEmpty()) return;
        Due due;
        try {
            due = readDue(db, clock);
        } catch (DataAccessException unavailable) {
            // A failed probe must not silence an independent queue. Use the
            // original, independently checked paths until the probe recovers.
            LoggerFactory.getLogger(DeliverySchedule.class).warn("Delivery readiness unavailable ({})",
                    unavailable.getClass().getSimpleName());
            due = new Due(true, true, true, true);
        }
        if (push.isPresent()) push.get().dispatch(due.meeting(), due.notice());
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
