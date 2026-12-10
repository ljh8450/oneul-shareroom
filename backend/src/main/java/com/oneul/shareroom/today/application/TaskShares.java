package com.oneul.shareroom.today.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.SHARE_ALREADY_PUBLISHED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;
import static com.oneul.shareroom.today.application.PersonalEvents.timestamp;

@Service
public class TaskShares {
    private static final String SELECT = """
            SELECT id, shared_by_membership_id, title, due_at, shared_at FROM personal_task_shares
            WHERE team_id = ? AND meeting_id = ? AND revoked_at IS NULL
            """;
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final TodayService today;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    TaskShares(JdbcTemplate jdbc, TeamService teams, TodayService today, WriteRequests writes, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.today = today;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Shares list(UUID team, UUID meeting, UUID actor) {
        teams.requireMember(team, actor);
        requireMeeting(team, meeting);
        return new Shares(jdbc.query(SELECT + "ORDER BY shared_at, id", TaskShares::share, team, meeting));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Share get(UUID team, UUID meeting, UUID actor, UUID id) {
        teams.requireMember(team, actor);
        return read(team, meeting, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Created create(UUID team, UUID meeting, UUID actor, UUID key, Preview preview) {
        UUID member = teams.lockForMember(team, actor);
        requireMeeting(team, meeting);
        var existing = jdbc.query(SELECT + "AND source_task_id = ?", TaskShares::share, team, meeting, preview.sourceTaskId())
                .stream().findFirst();
        UUID id = existing.map(Share::id).orElseGet(UUID::randomUUID);
        var previous = writes.claimSingle(actor, "sharePersonalTask", key, team + "\n" + meeting + "\n" + json.writeValueAsString(preview), id);
        if (previous.isPresent()) return reuse(read(team, meeting, previous.get()), preview);

        var source = today.getTask(preview.sourceTaskId(), actor);
        if (existing.isPresent()) return reuse(existing.get(), preview);
        Instant dueAt = preview.shareDueAt() ? source.dueAt() : null;
        if (!source.title().equals(preview.expectedTitle()) || !Objects.equals(dueAt, preview.expectedDueAt())) {
            throw new ApiFailure(VERSION_CONFLICT, "공유할 내용이 바뀌었어요. 다시 미리 봐 주세요.");
        }
        jdbc.update("""
                INSERT INTO personal_task_shares (id, team_id, meeting_id, shared_by_membership_id, source_task_id, title, due_at, shared_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, team, meeting, member, source.id(), source.title(), timestamp(dueAt), timestamp(clock.instant()));
        return new Created(read(team, meeting, id), true);
    }

    private static Created reuse(Share published, Preview preview) {
        if (!published.title().equals(preview.expectedTitle()) || !Objects.equals(published.dueAt(), preview.expectedDueAt())) {
            throw new ApiFailure(SHARE_ALREADY_PUBLISHED);
        }
        return new Created(published, false);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(UUID team, UUID meeting, UUID actor, UUID id) {
        UUID member = teams.lockForMember(team, actor);
        var publisher = jdbc.queryForList("""
                SELECT shared_by_membership_id FROM personal_task_shares WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, UUID.class, team, meeting, id).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (!publisher.equals(member)) throw new ApiFailure(FORBIDDEN);
        jdbc.update("UPDATE personal_task_shares SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", timestamp(clock.instant()), id);
    }

    private Share read(UUID team, UUID meeting, UUID id) {
        return jdbc.query(SELECT + "AND id = ?", TaskShares::share, team, meeting, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private void requireMeeting(UUID team, UUID meeting) {
        if (jdbc.queryForList("SELECT id FROM visible_team_meetings WHERE team_id = ? AND id = ?", UUID.class, team, meeting).isEmpty()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private static Share share(ResultSet row, int index) throws SQLException {
        Timestamp due = row.getTimestamp("due_at");
        return new Share(row.getObject("id", UUID.class), row.getObject("shared_by_membership_id", UUID.class),
                row.getString("title"), due == null ? null : due.toInstant(), row.getTimestamp("shared_at").toInstant());
    }

    public record Preview(UUID sourceTaskId, boolean shareDueAt, String expectedTitle, Instant expectedDueAt) {}
    public record Share(UUID id, UUID sharedByMembershipId, String title, Instant dueAt, Instant sharedAt) {}
    public record Shares(List<Share> items) {}
    public record Created(Share share, boolean created) {}
}
