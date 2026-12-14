package com.oneul.shareroom.support;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.REVIEW_NOT_READY;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
class AutomationRuns {
    private static final String WORK = """
            SELECT d.*, GREATEST(COALESCE(event.occurred_at, d.due_at), review.created_at, review.resolved_at) AS updated_at,
                CASE
                    WHEN review.status = 'OPEN' THEN 'WAITING_LEADER'
                    WHEN d.state = 'PENDING' THEN 'QUEUED'
                    WHEN d.state = 'SENDING' THEN 'RUNNING'
                    WHEN d.state = 'ACCEPTED' THEN 'DONE'
                    WHEN review.resolved_at >= event.occurred_at THEN 'DONE'
                    WHEN d.state IN ('FAILED', 'UNKNOWN') THEN 'REVIEW_OPERATOR'
                    ELSE 'CANCELED'
                END AS run_status
            FROM support_deliveries d
            LEFT JOIN LATERAL (SELECT h.occurred_at FROM delivery_status_events h WHERE h.delivery_id = d.id
                ORDER BY h.id DESC LIMIT 1) event ON true
            LEFT JOIN LATERAL (SELECT r.status, r.created_at, r.resolved_at FROM leader_review_requests r
                WHERE r.run_id = d.id ORDER BY (r.status = 'OPEN') DESC, r.created_at DESC, r.id DESC LIMIT 1) review ON true
            """;
    private final JdbcTemplate jdbc;
    private final SupportDeliveries deliveries;
    private final OperatorScope operators;
    private final TeamService teams;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    AutomationRuns(JdbcTemplate jdbc, SupportDeliveries deliveries, OperatorScope operators, TeamService teams,
            WriteRequests writes, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.deliveries = deliveries;
        this.operators = operators;
        this.teams = teams;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    public OpsPage.Page<Run> list(UUID actor, RunStatus status, OpsPage page) {
        operators.requireOperator(actor);
        String value = status == null ? null : status.name();
        var rows = jdbc.query("SELECT work.* FROM (" + WORK + """
                JOIN operator_roles access ON access.team_id = d.team_id AND access.account_id = ? AND access.revoked_at IS NULL
                ) work WHERE (?::text IS NULL OR CASE WHEN ? = 'FAILED' THEN state = 'FAILED' ELSE run_status = ? END)
                  AND (updated_at, id) < (?, ?)
                ORDER BY updated_at DESC, id DESC LIMIT ?
                """, this::readRun, actor, value, value, value, page.before(), page.beforeId(), page.limit() + 1);
        return page.page(rows, Run::updatedAt, Run::id);
    }

    @Transactional
    public RunDetail detail(UUID actor, UUID id) {
        deliveries.forOperator(actor, id);
        return new RunDetail(findRun(id), history(id));
    }

    @Transactional
    public Run retry(UUID actor, UUID id, UUID key) {
        var row = deliveries.forOperator(actor, id);
        var previous = writes.claimSingle(actor, "retryAutomationRun", key, id.toString(), id);
        if (previous.isEmpty()) deliveries.requeue(actor, row, null);
        return findRun(id);
    }

    @Transactional
    public ReviewCreated requestReview(UUID actor, UUID id, UUID key, ReviewWrite request) {
        var row = deliveries.forOperator(actor, id);
        if (row.meetingId() == null) throw new ApiFailure(REVIEW_NOT_READY);
        jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, row.teamId());
        var existing = jdbc.queryForList("""
                SELECT id FROM leader_review_requests WHERE run_id = ? AND reason = ? AND status = 'OPEN'
                """, UUID.class, id, request.reason().name()).stream().findFirst();
        UUID reviewId = existing.orElseGet(UUID::randomUUID);
        var previous = writes.claimSingle(actor, "requestTeamLeaderReview", key,
                id + "/" + json.writeValueAsString(request), reviewId);
        if (previous.isPresent()) return new ReviewCreated(findReview(row.teamId(), previous.get()), false);
        if (existing.isPresent()) return new ReviewCreated(findReview(row.teamId(), reviewId), false);
        jdbc.update("""
                INSERT INTO leader_review_requests (id, run_id, team_id, meeting_id, requested_by, reason, message, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, reviewId, id, row.teamId(), row.meetingId(), actor, request.reason().name(), request.message(),
                Timestamp.from(clock.instant()));
        operators.audit(row.teamId(), actor, null, id, "REVIEW_REQUESTED");
        return new ReviewCreated(findReview(row.teamId(), reviewId), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public OpsPage.Page<Review> reviews(UUID actor, UUID team, OpsPage page) {
        if (!teams.isLeader(team, actor)) throw new ApiFailure(FORBIDDEN);
        var rows = jdbc.query("""
                SELECT * FROM leader_review_requests WHERE team_id = ? AND (created_at, id) < (?, ?)
                ORDER BY created_at DESC, id DESC LIMIT ?
                """, this::readReview, team, page.before(), page.beforeId(), page.limit() + 1);
        return page.page(rows, Review::createdAt, Review::id);
    }

    @Transactional
    public Review resolve(UUID actor, UUID team, UUID id) {
        teams.lockForLeader(team, actor);
        var review = findReview(team, id);
        if (review.status().equals("RESOLVED")) return review;
        String check = review.reason() == ReviewReason.ATTENDANCE_UNCONFIRMED ? """
                SELECT EXISTS (SELECT 1 FROM meeting_attendance_versions WHERE team_id = ? AND meeting_id = ?
                    AND confirmed_at IS NOT NULL)
                """ : """
                SELECT EXISTS (SELECT 1 FROM minutes_publications WHERE team_id = ? AND meeting_id = ?)
                """;
        if (!Boolean.TRUE.equals(jdbc.queryForObject(check, Boolean.class, team, review.meetingId()))) {
            throw new ApiFailure(REVIEW_NOT_READY);
        }
        jdbc.update("UPDATE leader_review_requests SET status = 'RESOLVED', resolved_at = ?, resolved_by = ? WHERE id = ?",
                Timestamp.from(clock.instant()), actor, id);
        operators.audit(team, actor, null, review.runId(), "REVIEW_RESOLVED");
        return findReview(team, id);
    }

    private List<RunEvent> history(UUID id) {
        return jdbc.query("""
                SELECT * FROM (
                    SELECT occurred_at, CASE WHEN imported THEN 'DELIVERY_SNAPSHOT' ELSE COALESCE(error_code, status) END AS event,
                        attempt_count, NULL::text AS actor_name
                    FROM delivery_status_events WHERE delivery_id = ?
                    UNION ALL
                    SELECT e.occurred_at, e.kind, NULL, a.display_name FROM operator_audit_events e
                    JOIN accounts a ON a.id = e.actor_id WHERE e.run_id = ?
                ) events ORDER BY occurred_at DESC LIMIT 100
                """, (row, index) -> new RunEvent(row.getTimestamp("occurred_at").toInstant(), row.getString("event"),
                row.getObject("attempt_count", Integer.class), row.getString("actor_name")), id, id);
    }

    private Run findRun(UUID id) {
        return jdbc.query(WORK + "WHERE d.id = ?", this::readRun, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Review findReview(UUID team, UUID id) {
        return jdbc.query("SELECT * FROM leader_review_requests WHERE team_id = ? AND id = ?", this::readReview, team, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Run readRun(ResultSet row, int index) throws SQLException {
        var delivery = deliveries.read(row, index);
        return new Run(delivery.id(), delivery.teamId(), delivery.meetingId(), delivery.kind(),
                RunStatus.valueOf(row.getString("run_status")), delivery.attempts(), delivery.error(),
                row.getTimestamp("updated_at").toInstant(), deliveries.view(delivery));
    }

    private Review readReview(ResultSet row, int index) throws SQLException {
        return new Review(row.getObject("id", UUID.class), row.getObject("run_id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), ReviewReason.valueOf(row.getString("reason")), row.getString("status"),
                row.getString("message"), row.getTimestamp("created_at").toInstant(), SupportDeliveries.time(row.getTimestamp("resolved_at")));
    }

    static ReviewWrite parseReview(JsonNode body) {
        requireObjectSize(body, 2);
        return new ReviewWrite(enumValue(ReviewReason.class, stringValue(body.path("reason"))),
                requiredText(stringValue(body.path("message")), 500));
    }

    enum RunStatus { QUEUED, RUNNING, REVIEW_OPERATOR, WAITING_LEADER, DONE, FAILED, CANCELED }
    enum ReviewReason { ATTENDANCE_UNCONFIRMED, SHARE_CONFIRMATION }
    record Run(UUID id, UUID teamId, UUID meetingId, String kind, RunStatus status, int attempts, String reasonCode,
            Instant updatedAt, SupportDeliveries.Delivery delivery) {}
    record RunDetail(Run run, List<RunEvent> events) {}
    record RunEvent(Instant at, String event, Integer attempt, String actorName) {}
    record Review(UUID id, UUID runId, UUID teamId, UUID meetingId, ReviewReason reason, String status, String message,
            Instant createdAt, Instant resolvedAt) {}
    record ReviewWrite(ReviewReason reason, String message) {}
    record ReviewCreated(Review review, boolean created) {}
}
