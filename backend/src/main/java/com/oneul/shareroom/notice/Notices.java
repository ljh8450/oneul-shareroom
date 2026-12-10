package com.oneul.shareroom.notice;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.TreeSet;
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

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
public class Notices {
    private static final String DISPATCH = """
            SELECT d.id, d.sequence, d.meeting_id, d.source_message_id, d.publication_id,
                CASE WHEN auto.kind='SCHEDULE' THEN 'SCHEDULE_UPDATE' WHEN auto.kind IS NOT NULL THEN 'PREPARATION'
                     ELSE d.kind END AS kind, d.title, d.deliver_at, d.status,
                (SELECT count(*) FROM notice_recipients r WHERE r.dispatch_id = d.id) AS recipient_count
            FROM notice_dispatches d LEFT JOIN team_notice_publications auto ON auto.dispatch_id=d.id WHERE d.team_id = ?
            """;
    private static final String CURRENT_AUTOMATION = """
            LEFT JOIN team_notice_publications auto ON auto.dispatch_id=r.dispatch_id
            LEFT JOIN current_team_notice_publications live ON live.dispatch_id=auto.dispatch_id
            WHERE m.account_id=? AND m.revoked_at IS NULL AND (auto.dispatch_id IS NULL OR live.dispatch_id IS NOT NULL)
            """;
    private static final String ACTIVE_RECIPIENT = """
            FROM notice_recipients r JOIN memberships m ON m.id = r.membership_id
            """ + CURRENT_AUTOMATION;
    private static final String INBOX = """
            SELECT r.id, r.sequence, r.dispatch_id, r.team_id, d.meeting_id, coalesce(live.publication_id,d.publication_id) AS publication_id,
                d.title, coalesce(live.body,d.body) AS body, r.created_at, r.read_at
            FROM notice_recipients r JOIN memberships m ON m.id = r.membership_id
            JOIN notice_dispatches d ON d.id = r.dispatch_id
            """ + CURRENT_AUTOMATION;

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    Notices(JdbcTemplate jdbc, TeamService teams, WriteRequests writes, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Dispatch compose(UUID teamId, UUID meetingId, UUID actor, UUID key, Compose request) {
        teams.lockForLeader(teamId, actor);
        UUID id = UUID.randomUUID();
        String normalized = json.writeValueAsString(new ComposeScope(teamId, meetingId, request));
        var previous = writes.claimSingle(actor, "composeNotice", key, normalized, id);
        if (previous.isPresent()) return dispatch(teamId, previous.get());

        if (meetingId != null && !exists("SELECT EXISTS (SELECT 1 FROM visible_team_meetings WHERE team_id = ? AND id = ?)",
                teamId, meetingId)) throw new ApiFailure(NOT_FOUND);
        if (request.sourceMessageId() != null && (meetingId == null || !exists("""
                SELECT EXISTS (SELECT 1 FROM meeting_chat_messages WHERE team_id = ? AND meeting_id = ? AND id = ?)
                """, teamId, meetingId, request.sourceMessageId()))) throw new ApiFailure(VALIDATION_FAILED);

        Instant now = now();
        Instant deliverAt = request.deliverAt() == null ? now : request.deliverAt();
        if (request.deliverAt() != null && !deliverAt.isAfter(now)) throw new ApiFailure(VALIDATION_FAILED);
        boolean selected = request.audience() == Audience.SELECTED;
        insertDispatch(id, teamId, meetingId, request.sourceMessageId(), null, selected ? "DIRECT" : "TEAM",
                request.title(), request.body(), deliverAt, now);
        for (UUID member : request.membershipIds()) {
            if (jdbc.update("""
                    INSERT INTO notice_targets (team_id, dispatch_id, membership_id)
                    SELECT team_id, ?, id FROM memberships WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                    """, id, teamId, member) != 1) throw new ApiFailure(VALIDATION_FAILED);
        }
        if (request.deliverAt() == null) publish(id, teamId, now);
        return dispatch(teamId, id);
    }

    @Transactional
    public Dispatch notifyAbsent(UUID teamId, UUID meetingId, UUID publicationId, UUID actor, UUID key) {
        teams.lockForLeader(teamId, actor);
        UUID id = jdbc.queryForList("SELECT id FROM notice_dispatches WHERE publication_id = ?", UUID.class,
                publicationId).stream().findFirst().orElseGet(UUID::randomUUID);
        if (key != null) {
            var previous = writes.claimSingle(actor, "noticeAbsentMinutes", key,
                    teamId + "/" + meetingId + "/" + publicationId, id);
            if (previous.isPresent()) return dispatch(teamId, previous.get());
        }
        String title = jdbc.queryForList("""
                SELECT p.content->>'title' FROM minutes_publications p
                JOIN visible_team_meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                WHERE p.team_id = ? AND p.meeting_id = ? AND p.id = ?
                """, String.class, teamId, meetingId, publicationId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (!exists("""
                SELECT EXISTS (SELECT 1 FROM meeting_attendance_versions
                    WHERE team_id = ? AND meeting_id = ? AND confirmed_at IS NOT NULL)
                """, teamId, meetingId)) throw new ApiFailure(ATTENDANCE_NOT_CONFIRMED);

        Instant now = now();
        insertDispatch(id, teamId, meetingId, null, publicationId, "ABSENT_MINUTES", title,
                "게시된 회의록에서 결정 사항을 확인해 주세요.", now, now);
        publish(id, teamId, now);
        return dispatch(teamId, id);
    }

    private void insertDispatch(UUID id, UUID teamId, UUID meetingId, UUID messageId, UUID publicationId,
            String kind, String title, String body, Instant deliverAt, Instant now) {
        jdbc.update("""
                INSERT INTO notice_dispatches
                    (id, team_id, meeting_id, source_message_id, publication_id, kind, title, body, deliver_at, created_at, status)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'PENDING') ON CONFLICT (publication_id) DO NOTHING
                """, id, teamId, meetingId, messageId, publicationId, kind, title, body, Timestamp.from(deliverAt), Timestamp.from(now));
    }

    @Transactional
    public void cancel(UUID teamId, UUID id, UUID actor) {
        teams.lockForLeader(teamId, actor);
        var existing = dispatch(teamId, id);
        if (existing.status().equals("CANCELED")) return;
        if (!existing.status().equals("PENDING")) throw new ApiFailure(NOTICE_ALREADY_PUBLISHED);
        jdbc.update("UPDATE notice_dispatches SET status = 'CANCELED', canceled_at = ? WHERE team_id = ? AND id = ?",
                Timestamp.from(now()), teamId, id);
    }

    @Transactional
    public boolean publishNext() {
        Instant now = now();
        var next = jdbc.query("""
                SELECT id, team_id FROM notice_dispatches WHERE status = 'PENDING' AND deliver_at <= ?
                ORDER BY deliver_at, sequence LIMIT 1
                """, (row, index) -> new Due(row.getObject("id", UUID.class), row.getObject("team_id", UUID.class)),
                Timestamp.from(now));
        if (next.isEmpty()) return false;
        var due = next.getFirst();
        // Team writes take this lock before changing membership or canceling a reservation.
        jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, due.teamId());
        if (dispatch(due.teamId(), due.id()).status().equals("PENDING")) publish(due.id(), due.teamId(), now);
        return true;
    }

    private void publish(UUID id, UUID teamId, Instant now) {
        jdbc.update("""
                WITH new_recipients AS (
                    INSERT INTO notice_recipients (team_id, dispatch_id, membership_id, created_at)
                    SELECT d.team_id, d.id, m.id, ? FROM notice_dispatches d
                    JOIN memberships m ON m.team_id = d.team_id AND m.revoked_at IS NULL
                    WHERE d.id = ? AND d.team_id = ? AND (
                        d.kind = 'TEAM'
                        OR (d.kind = 'DIRECT' AND EXISTS (SELECT 1 FROM notice_targets t
                            WHERE t.dispatch_id = d.id AND t.membership_id = m.id))
                        OR (d.kind = 'ABSENT_MINUTES' AND EXISTS (SELECT 1 FROM meeting_attendance a
                            WHERE a.meeting_id = d.meeting_id AND a.membership_id = m.id AND a.status = 'ABSENT'))
                    ) ON CONFLICT (dispatch_id, membership_id) DO NOTHING RETURNING id, membership_id
                )
                INSERT INTO notice_delivery_attempts (recipient_id, subscription_id, subscription_updated_at, queued_at)
                SELECT r.id, s.id, s.updated_at, ? FROM new_recipients r JOIN memberships m ON m.id = r.membership_id
                JOIN push_subscriptions s ON s.account_id = m.account_id AND s.revoked_at IS NULL
                """, Timestamp.from(now), id, teamId, Timestamp.from(now));
        jdbc.update("UPDATE notice_dispatches SET status = 'PUBLISHED' WHERE id = ?", id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DispatchList history(UUID teamId, UUID actor, Page page) {
        if (!teams.isLeader(teamId, actor)) throw new ApiFailure(FORBIDDEN);
        var rows = jdbc.query(DISPATCH + "AND d.sequence < ? ORDER BY d.sequence DESC LIMIT ?", this::readDispatch,
                teamId, page.before(), page.limit() + 1);
        return new DispatchList(rows.stream().limit(page.limit()).map(Sequenced::item).toList(), page.next(rows));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Inbox inbox(UUID actor, Page page) {
        var rows = jdbc.query(INBOX + "AND r.sequence < ? ORDER BY r.sequence DESC LIMIT ?", this::readInbox,
                actor, page.before(), page.limit() + 1);
        long unread = jdbc.queryForObject("SELECT count(*) " + ACTIVE_RECIPIENT + "AND r.read_at IS NULL",
                Long.class, actor);
        return new Inbox(rows.stream().limit(page.limit()).map(Sequenced::item).toList(), unread, page.next(rows));
    }

    @Transactional
    public InboxNotice markRead(UUID actor, UUID id) {
        var current = inboxItem(actor, id);
        teams.lockForMember(current.teamId(), actor);
        jdbc.update("UPDATE notice_recipients SET read_at = ? WHERE id = ? AND read_at IS NULL", Timestamp.from(now()), id);
        return inboxItem(actor, id);
    }

    private Dispatch dispatch(UUID teamId, UUID id) {
        return jdbc.query(DISPATCH + "AND d.id = ?", this::readDispatch, teamId, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND)).item();
    }

    private InboxNotice inboxItem(UUID actor, UUID id) {
        return jdbc.query(INBOX + "AND r.id = ?", this::readInbox, actor, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND)).item();
    }

    private Sequenced<Dispatch> readDispatch(ResultSet row, int index) throws SQLException {
        return new Sequenced<>(row.getLong("sequence"), new Dispatch(row.getObject("id", UUID.class),
                row.getString("kind"), row.getString("title"), row.getTimestamp("deliver_at").toInstant(),
                row.getString("status"), row.getLong("recipient_count"), row.getObject("meeting_id", UUID.class),
                row.getObject("source_message_id", UUID.class), row.getObject("publication_id", UUID.class)));
    }

    private Sequenced<InboxNotice> readInbox(ResultSet row, int index) throws SQLException {
        Timestamp readAt = row.getTimestamp("read_at");
        return new Sequenced<>(row.getLong("sequence"), new InboxNotice(row.getObject("id", UUID.class),
                row.getObject("dispatch_id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), row.getObject("publication_id", UUID.class),
                row.getString("title"), row.getString("body"), row.getTimestamp("created_at").toInstant(),
                readAt == null ? null : readAt.toInstant()));
    }

    private boolean exists(String sql, Object... arguments) {
        return Boolean.TRUE.equals(jdbc.queryForObject(sql, Boolean.class, arguments));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    static Compose parseCompose(JsonNode body) {
        requireObjectSize(body, 6);
        var audience = enumValue(Audience.class, stringValue(body.path("audience")));
        var ids = body.path("membershipIds");
        if (!ids.isArray() || ids.size() > 100 || ids.isEmpty() != (audience == Audience.TEAM)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var members = new TreeSet<UUID>();
        for (var value : ids) {
            if (!members.add(parseUuid(stringValue(value)))) throw new ApiFailure(VALIDATION_FAILED);
        }
        var source = body.path("sourceMessageId");
        return new Compose(requiredText(stringValue(body.path("title")), 120),
                requiredText(stringValue(body.path("body")), 2000), audience, List.copyOf(members),
                timestamp(body.path("deliverAt")), source.isNull() ? null : parseUuid(stringValue(source)));
    }

    enum Audience { SELECTED, TEAM }
    record Compose(String title, String body, Audience audience, List<UUID> membershipIds, Instant deliverAt,
            UUID sourceMessageId) {}
    private record ComposeScope(UUID teamId, UUID meetingId, Compose request) {}
    private record Due(UUID id, UUID teamId) {}
    private record Sequenced<T>(long sequence, T item) {}
    record Page(long before, int limit) {
        static Page parse(String cursor, String limit) {
            try {
                long before = cursor == null ? Long.MAX_VALUE : Long.parseLong(cursor);
                int count = Integer.parseInt(limit);
                if (before < 1 || count < 1 || count > 100) throw new ApiFailure(VALIDATION_FAILED);
                return new Page(before, count);
            } catch (NumberFormatException invalid) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
        }

        String next(List<? extends Sequenced<?>> rows) {
            return rows.size() > limit ? Long.toString(rows.get(limit - 1).sequence()) : null;
        }
    }
    public record Dispatch(UUID id, String kind, String title, Instant deliverAt, String status, long recipientCount,
            UUID meetingId, UUID sourceMessageId, UUID publicationId) {}
    record DispatchList(List<Dispatch> items, String nextCursor) {}
    record InboxNotice(UUID id, UUID dispatchId, UUID teamId, UUID meetingId, UUID publicationId, String title,
            String body, Instant createdAt, Instant readAt) {}
    record Inbox(List<InboxNotice> items, long unreadCount, String nextCursor) {}
}
