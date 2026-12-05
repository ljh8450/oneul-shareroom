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
import com.oneul.shareroom.team.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.SUPPORT_TICKET_CLOSED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
class SupportTickets {
    private static final TypeReference<List<Reply>> REPLIES = new TypeReference<>() {};
    private static final String SELECT = """
            SELECT t.*, COALESCE((SELECT jsonb_agg(jsonb_build_object('body', r.body, 'repliedAt', r.replied_at)
                ORDER BY r.replied_at, r.id) FROM support_replies r WHERE r.ticket_id = t.id), '[]'::jsonb) AS replies
            FROM support_tickets t
            """;
    private static final String PAGE = "AND (t.created_at, t.id) < (?, ?) ORDER BY t.created_at DESC, t.id DESC LIMIT ?";

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final OperatorScope operators;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    SupportTickets(JdbcTemplate jdbc, TeamService teams, OperatorScope operators, WriteRequests writes,
            ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.operators = operators;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Created create(UUID actor, UUID key, TicketWrite request) {
        UUID membership = teams.lockForMember(request.teamId(), actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "createSupportTicket", key, json.writeValueAsString(request), id);
        if (previous.isPresent()) return new Created(find(previous.get()), false);
        if (request.meetingId() != null && jdbc.queryForList("SELECT id FROM visible_team_meetings WHERE team_id = ? AND id = ?",
                UUID.class, request.teamId(), request.meetingId()).isEmpty()) throw new ApiFailure(NOT_FOUND);
        jdbc.update("""
                INSERT INTO support_tickets (id, requester_id, membership_id, team_id, meeting_id, category, title, body, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, actor, membership, request.teamId(), request.meetingId(), request.category().name(),
                request.title(), request.body(), Timestamp.from(clock.instant()));
        return new Created(find(id), true);
    }

    public OpsPage.Page<Ticket> mine(UUID actor, OpsPage page) {
        return page.page(jdbc.query(SELECT + "WHERE t.requester_id = ? " + PAGE, this::read, actor,
                page.before(), page.beforeId(), page.limit() + 1), Ticket::createdAt, Ticket::id);
    }

    public OpsPage.Page<Ticket> list(UUID actor, TicketStatus status, OpsPage page) {
        operators.requireOperator(actor);
        return page.page(jdbc.query(SELECT + """
                JOIN operator_roles access ON access.team_id = t.team_id AND access.revoked_at IS NULL
                WHERE access.account_id = ? AND (?::text IS NULL OR t.status = ?)
                """ + PAGE, this::read, actor, status == null ? null : status.name(), status == null ? null : status.name(),
                page.before(), page.beforeId(), page.limit() + 1), Ticket::createdAt, Ticket::id);
    }

    @Transactional
    public Ticket view(UUID actor, UUID id) {
        var ticket = forOperator(actor, id, false);
        operators.audit(ticket.teamId(), actor, id, null, "TICKET_VIEWED");
        return ticket;
    }

    @Transactional
    public Ticket reply(UUID actor, UUID id, UUID key, ReplyWrite request) {
        var ticket = forOperator(actor, id, true);
        UUID replyId = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "replyToSupportTicket", key, id + "/" + json.writeValueAsString(request), replyId);
        if (previous.isPresent()) return ticket;
        if (ticket.status() == TicketStatus.CLOSED || ticket.replies().size() >= 100) throw new ApiFailure(SUPPORT_TICKET_CLOSED);
        jdbc.update("INSERT INTO support_replies (id, ticket_id, operator_id, body, replied_at) VALUES (?, ?, ?, ?, ?)",
                replyId, id, actor, request.body(), Timestamp.from(clock.instant()));
        jdbc.update("UPDATE support_tickets SET status = ? WHERE id = ?", request.close() ? "CLOSED" : "IN_PROGRESS", id);
        operators.audit(ticket.teamId(), actor, id, null, request.close() ? "CLOSED" : "REPLIED");
        return find(id);
    }

    Ticket forOperator(UUID actor, UUID id, boolean lock) {
        operators.requireOperator(actor);
        UUID team = jdbc.queryForList("SELECT team_id FROM support_tickets WHERE id = ?", UUID.class, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        operators.requireTeam(actor, team);
        if (lock) jdbc.queryForObject("SELECT id FROM support_tickets WHERE id = ? FOR UPDATE", UUID.class, id);
        return find(id);
    }

    private Ticket find(UUID id) {
        return jdbc.query(SELECT + "WHERE t.id = ?", this::read, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Ticket read(ResultSet row, int index) throws SQLException {
        return new Ticket(row.getObject("id", UUID.class), row.getObject("requester_id", UUID.class),
                row.getObject("team_id", UUID.class), row.getObject("meeting_id", UUID.class),
                Category.valueOf(row.getString("category")), row.getString("title"), row.getString("body"),
                TicketStatus.valueOf(row.getString("status")), json.readValue(row.getString("replies"), REPLIES),
                row.getTimestamp("created_at").toInstant());
    }

    static TicketWrite parseTicket(JsonNode body) {
        requireObjectSize(body, 5);
        var meeting = body.path("meetingId");
        return new TicketWrite(parseUuid(stringValue(body.path("teamId"))),
                meeting.isNull() ? null : parseUuid(stringValue(meeting)),
                enumValue(Category.class, stringValue(body.path("category"))),
                requiredText(stringValue(body.path("title")), 120), requiredText(stringValue(body.path("body")), 4000));
    }

    static ReplyWrite parseReply(JsonNode body) {
        requireObjectSize(body, 2);
        var close = body.path("close");
        if (!close.isBoolean()) throw new ApiFailure(VALIDATION_FAILED);
        return new ReplyWrite(requiredText(stringValue(body.path("body")), 4000), close.asBoolean());
    }

    enum Category { PUSH_MISSING, SCHEDULE, ACCESS, OTHER }
    enum TicketStatus { OPEN, IN_PROGRESS, CLOSED }
    record TicketWrite(UUID teamId, UUID meetingId, Category category, String title, String body) {}
    record ReplyWrite(String body, boolean close) {}
    record Reply(String body, Instant repliedAt) {}
    record Ticket(UUID id, @com.fasterxml.jackson.annotation.JsonIgnore UUID requesterId, UUID teamId, UUID meetingId,
            Category category, String title, String body, TicketStatus status, List<Reply> replies, Instant createdAt) {}
    record Created(Ticket ticket, boolean created) {}
}
