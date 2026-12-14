package com.oneul.shareroom.support.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.support.OpsPage;
import com.oneul.shareroom.support.domain.Ticket;
import com.oneul.shareroom.support.domain.Ticket.Category;
import com.oneul.shareroom.support.domain.Ticket.Reply;
import com.oneul.shareroom.support.domain.Ticket.ReplyWrite;
import com.oneul.shareroom.support.domain.Ticket.Status;
import com.oneul.shareroom.support.domain.Ticket.TicketWrite;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class TicketRepository {
    private static final TypeReference<List<Reply>> REPLIES = new TypeReference<>() {};
    private static final String SELECT = """
            SELECT t.*, COALESCE((SELECT jsonb_agg(jsonb_build_object('body', r.body, 'repliedAt', r.replied_at)
                ORDER BY r.replied_at, r.id) FROM support_replies r WHERE r.ticket_id = t.id), '[]'::jsonb) AS replies
            FROM support_tickets t
            """;
    private static final String PAGE = "AND (t.created_at, t.id) < (?, ?) ORDER BY t.created_at DESC, t.id DESC LIMIT ?";

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    TicketRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public boolean meetingVisible(UUID team, UUID meeting) {
        return !jdbc.queryForList("SELECT id FROM visible_team_meetings WHERE team_id = ? AND id = ?",
                UUID.class, team, meeting).isEmpty();
    }

    public void insert(UUID id, UUID actor, UUID membership, TicketWrite request, Instant now) {
        jdbc.update("""
                INSERT INTO support_tickets (id, requester_id, membership_id, team_id, meeting_id, category, title, body, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, actor, membership, request.teamId(), request.meetingId(), request.category().name(),
                request.title(), request.body(), Timestamp.from(now));
    }

    public OpsPage.Page<Ticket> mine(UUID actor, OpsPage page) {
        return page.page(jdbc.query(SELECT + "WHERE t.requester_id = ? " + PAGE, this::read, actor,
                page.before(), page.beforeId(), page.limit() + 1), Ticket::createdAt, Ticket::id);
    }

    public OpsPage.Page<Ticket> list(UUID actor, boolean master, Status status, Category category,
            Ticket.Scope scope, OpsPage page) {
        return page.page(jdbc.query(SELECT + """
                WHERE ((t.team_id IS NULL AND ?) OR EXISTS (
                    SELECT 1 FROM operator_roles access WHERE access.team_id = t.team_id
                    AND access.revoked_at IS NULL AND access.account_id = ?))
                  AND t.status = COALESCE(?::text, t.status) AND t.category = COALESCE(?::text, t.category)
                  AND (t.team_id IS NULL) = COALESCE(?::boolean, (t.team_id IS NULL))
                """ + PAGE, this::read, master, actor, status == null ? null : status.name(),
                category == null ? null : category.name(), scope == null ? null : scope == Ticket.Scope.GENERAL,
                page.before(), page.beforeId(), page.limit() + 1), Ticket::createdAt, Ticket::id);
    }

    public void insertReply(UUID replyId, UUID ticket, UUID actor, ReplyWrite request, Instant now) {
        jdbc.update("INSERT INTO support_replies (id, ticket_id, operator_id, body, replied_at) VALUES (?, ?, ?, ?, ?)",
                replyId, ticket, actor, request.body(), Timestamp.from(now));
        jdbc.update("UPDATE support_tickets SET status = ? WHERE id = ?", request.close() ? "CLOSED" : "IN_PROGRESS", ticket);
    }

    public UUID teamOf(UUID id) {
        var rows = jdbc.queryForList("SELECT team_id FROM support_tickets WHERE id = ?", UUID.class, id);
        if (rows.isEmpty()) throw new ApiFailure(NOT_FOUND);
        return rows.getFirst();
    }

    public void lock(UUID id) {
        jdbc.queryForObject("SELECT id FROM support_tickets WHERE id = ? FOR UPDATE", UUID.class, id);
    }

    public Ticket find(UUID id) {
        return jdbc.query(SELECT + "WHERE t.id = ?", this::read, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Ticket read(ResultSet row, int index) throws SQLException {
        return new Ticket(row.getObject("id", UUID.class), row.getObject("requester_id", UUID.class),
                row.getObject("team_id", UUID.class), row.getObject("meeting_id", UUID.class),
                Category.valueOf(row.getString("category")), row.getString("title"), row.getString("body"),
                Status.valueOf(row.getString("status")), json.readValue(row.getString("replies"), REPLIES),
                row.getTimestamp("created_at").toInstant());
    }
}
