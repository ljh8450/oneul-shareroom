package com.oneul.shareroom.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.support.application.SupportTickets;
import com.oneul.shareroom.support.domain.Ticket;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.push.application.MeetingReminders;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.DELIVERY_NOT_RETRYABLE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.SUPPORT_TICKET_CLOSED;

@Service
class SupportDeliveries {
    private static final Set<String> TERMINAL_ERRORS = Set.of("HTTP_404", "HTTP_410", "NOTICE_EXPIRED", "NETWORK_ERROR");
    private static final String TICKET_SCOPE = "d.team_id = ? AND d.account_id = ? AND (?::uuid IS NULL OR d.meeting_id = ?)";

    private final JdbcTemplate jdbc;
    private final SupportTickets tickets;
    private final OperatorScope operators;
    private final MeetingReminders reminders;
    private final WriteRequests writes;
    private final Clock clock;

    SupportDeliveries(JdbcTemplate jdbc, SupportTickets tickets, OperatorScope operators, MeetingReminders reminders,
            WriteRequests writes, Clock clock) {
        this.jdbc = jdbc;
        this.tickets = tickets;
        this.operators = operators;
        this.reminders = reminders;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public Timeline timeline(UUID actor, UUID ticketId) {
        var ticket = tickets.forOperator(actor, ticketId, false);
        operators.audit(ticket.teamId(), actor, ticketId, null, "TIMELINE_VIEWED");
        var rows = jdbc.query("SELECT d.* FROM support_deliveries d WHERE " + TICKET_SCOPE
                + " ORDER BY d.due_at DESC, d.id DESC LIMIT 100", this::read,
                ticket.teamId(), ticket.requesterId(), ticket.meetingId(), ticket.meetingId());
        var items = jdbc.query("""
                WITH events AS (
                    SELECT CASE WHEN h.imported THEN 'MEETING_SNAPSHOT' WHEN h.status = 'CANCELED' THEN 'MEETING_CANCELED'
                        ELSE 'MEETING_UPDATED' END AS type,
                        h.occurred_at, h.id AS ordering, h.meeting_id, NULL::uuid AS delivery_id,
                        h.status::text AS reason_code, h.starts_at, h.schedule_revision, NULL::text AS actor_name
                    FROM meeting_schedule_events h WHERE h.team_id = ? AND h.meeting_id = ?
                    UNION ALL
                    SELECT CASE WHEN h.imported THEN 'DELIVERY_SNAPSHOT' WHEN h.status = 'PENDING' THEN 'DELIVERY_QUEUED'
                        WHEN h.status = 'CANCELED' THEN 'DELIVERY_CANCELED'
                        ELSE 'DELIVERY_ATTEMPTED' END, h.occurred_at, h.id, d.meeting_id, d.id,
                        COALESCE(h.error_code, h.status), NULL, NULL, NULL
                    FROM delivery_status_events h JOIN support_deliveries d ON d.id = h.delivery_id WHERE
                """ + TICKET_SCOPE + """
                    UNION ALL
                    SELECT 'OPERATOR_ACTION', e.occurred_at, e.id, ?, e.run_id, e.kind, NULL, NULL, a.display_name
                    FROM operator_audit_events e JOIN accounts a ON a.id = e.actor_id WHERE e.ticket_id = ? AND e.team_id = ?
                ) SELECT * FROM events ORDER BY occurred_at DESC, ordering DESC LIMIT 100
                """, this::readTimelineEvent, ticket.teamId(), ticket.meetingId(), ticket.teamId(), ticket.requesterId(),
                ticket.meetingId(), ticket.meetingId(), ticket.meetingId(), ticketId, ticket.teamId());
        return new Timeline(ticketId, items, rows.stream().map(this::view).toList());
    }

    @Transactional
    public Delivery retryFromTicket(UUID actor, UUID ticketId, UUID deliveryId, UUID key) {
        var ticket = tickets.forOperator(actor, ticketId, true);
        var current = jdbc.query("SELECT d.* FROM support_deliveries d WHERE d.id = ? AND " + TICKET_SCOPE,
                this::read, deliveryId, ticket.teamId(), ticket.requesterId(), ticket.meetingId(), ticket.meetingId())
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        var previous = writes.claimSingle(actor, "retrySupportDelivery", key, ticketId + "/" + deliveryId, deliveryId);
        if (previous.isPresent()) return view(current);
        if (ticket.status() == Ticket.Status.CLOSED) throw new ApiFailure(SUPPORT_TICKET_CLOSED);
        return view(requeue(actor, current, ticketId));
    }

    DeliveryRow forOperator(UUID actor, UUID id) {
        operators.requireOperator(actor);
        var current = find(id);
        operators.requireTeam(actor, current.teamId());
        return current;
    }

    DeliveryRow requeue(UUID actor, DeliveryRow original, UUID ticketId) {
        jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, original.teamId());
        reminders.lockAccount(original.accountId());
        var current = find(original.id());
        Instant now = clock.instant();
        if (!canRetry(current, now)) throw new ApiFailure(DELIVERY_NOT_RETRYABLE);
        int updated = current.kind().equals("MEETING_REMINDER") ? jdbc.update("""
                UPDATE reminder_jobs SET status = 'PENDING', retry_after = ?, last_error_code = NULL
                WHERE id = ? AND status = 'FAILED' AND provider_accepted_at IS NULL
                """, Timestamp.from(now), current.id()) : jdbc.update("""
                UPDATE notice_delivery_attempts SET status = 'PENDING', attempted_at = NULL, finished_at = NULL, error_code = NULL
                WHERE id = ? AND status = 'FAILED'
                """, current.id());
        if (updated == 0) throw new ApiFailure(DELIVERY_NOT_RETRYABLE);
        operators.audit(current.teamId(), actor, ticketId, current.id(), "DELIVERY_REQUEUED");
        return find(current.id());
    }

    private DeliveryRow find(UUID id) {
        return jdbc.query("SELECT * FROM support_deliveries WHERE id = ?", this::read, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    Delivery view(DeliveryRow row) {
        return new Delivery(row.id(), row.attempts(), row.state(), row.dueAt(), row.acceptedAt(), row.error(),
                row.subscriptionRevoked() ? "REVOKED" : "ACTIVE", "UNKNOWN", canRetry(row, clock.instant()));
    }

    private static boolean canRetry(DeliveryRow row, Instant now) {
        return row.state().equals("FAILED") && row.acceptedAt() == null && row.error() != null
                && !TERMINAL_ERRORS.contains(row.error()) && row.eligible()
                && row.retryUntil() != null && now.isBefore(row.retryUntil());
    }

    DeliveryRow read(ResultSet row, int index) throws SQLException {
        return new DeliveryRow(row.getObject("id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), row.getObject("account_id", UUID.class), row.getString("kind"),
                row.getString("state"), row.getInt("attempt_count"), row.getTimestamp("due_at").toInstant(),
                time(row.getTimestamp("accepted_at")), row.getString("error_code"), row.getTimestamp("subscription_revoked_at") != null,
                time(row.getTimestamp("retry_until")), row.getBoolean("eligible"));
    }

    private TimelineItem readTimelineEvent(ResultSet row, int index) throws SQLException {
        return new TimelineItem(row.getString("type"), row.getTimestamp("occurred_at").toInstant(),
                row.getObject("meeting_id", UUID.class), row.getObject("delivery_id", UUID.class), row.getString("reason_code"),
                time(row.getTimestamp("starts_at")), row.getObject("schedule_revision", Integer.class), row.getString("actor_name"));
    }

    static Instant time(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    record DeliveryRow(UUID id, UUID teamId, UUID meetingId, UUID accountId, String kind, String state, int attempts,
            Instant dueAt, Instant acceptedAt, String error, boolean subscriptionRevoked, Instant retryUntil, boolean eligible) {}
    record Delivery(UUID id, int attempts, String state, Instant dueAt, Instant acceptedAt, String lastErrorCode,
            String subscriptionState, String deviceDisplayState, boolean retryable) {}
    record TimelineItem(String type, Instant at, UUID meetingId, UUID deliveryId, String reasonCode,
            Instant startsAt, Integer scheduleRevision, String actorName) {}
    record Timeline(UUID ticketId, List<TimelineItem> items, List<Delivery> deliveries) {}
}
