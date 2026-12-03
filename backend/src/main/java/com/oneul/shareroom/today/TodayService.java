package com.oneul.shareroom.today;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.team.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
class TodayService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String SELECT_PERSONAL_TASK = """
            SELECT t.id, t.title, t.planned_date, t.completed_at, t.memo, t.version,
                   source.team_id, source.meeting_id, source.preparation_id, source.status, source.due_at
            FROM personal_tasks t
            LEFT JOIN (
                SELECT member.account_id, p.team_id, p.meeting_id, p.id AS preparation_id, m.status,
                       CASE WHEN p.due_kind = 'FIXED' THEN p.fixed_due_at
                            WHEN m.status <> 'CANCELED' THEN m.starts_at END AS due_at
                FROM preparations p
                JOIN meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                JOIN memberships member ON member.team_id = p.team_id AND member.revoked_at IS NULL
            ) source ON source.preparation_id = t.preparation_id AND source.account_id = t.owner_id
            """;

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final Clock clock;

    TodayService(JdbcTemplate jdbc, TeamService teams, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Today get(UUID ownerId) {
        LocalDate date = LocalDate.ofInstant(clock.instant(), SEOUL);
        Timestamp start = Timestamp.from(date.atStartOfDay(SEOUL).toInstant());
        Timestamp end = Timestamp.from(date.plusDays(1).atStartOfDay(SEOUL).toInstant());

        var meetings = jdbc.query("""
                SELECT m.id, m.team_id, m.title, m.starts_at
                FROM meetings m
                JOIN memberships member ON member.team_id = m.team_id
                WHERE member.account_id = ? AND member.revoked_at IS NULL AND m.status = 'SCHEDULED'
                    AND m.starts_at >= ? AND m.starts_at < ?
                ORDER BY m.starts_at, m.id
                """, (row, index) -> new TodayMeeting(row.getObject("id", UUID.class),
                row.getObject("team_id", UUID.class), row.getString("title"), row.getTimestamp("starts_at").toInstant()),
                ownerId, start, end);

        var tasks = jdbc.query(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id = ? AND (t.completed_at IS NULL OR (t.completed_at >= ? AND t.completed_at < ?))
                ORDER BY (t.completed_at IS NOT NULL), t.created_at, t.id
                """, TodayService::personalTask, ownerId, start, end);
        return new Today(date, SEOUL.getId(), meetings, tasks);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CapturedTask capture(UUID teamId, UUID meetingId, UUID preparationId, UUID ownerId) {
        UUID membershipId = teams.lockForMember(teamId, ownerId);
        var preparation = jdbc.query("""
                SELECT p.title, p.assignee_membership_id, m.status IN ('UNSCHEDULED', 'SCHEDULED') AS meeting_open
                FROM preparations p JOIN meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                WHERE p.team_id = ? AND p.meeting_id = ? AND p.id = ?
                """, (row, index) -> new Preparation(row.getString("title"),
                row.getObject("assignee_membership_id", UUID.class), row.getBoolean("meeting_open")),
                teamId, meetingId, preparationId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (preparation.assigneeMembershipId() != null && !membershipId.equals(preparation.assigneeMembershipId())) {
            throw new ApiFailure(FORBIDDEN);
        }

        boolean created = false;
        if (preparation.meetingOpen()) {
            Instant now = clock.instant();
            created = jdbc.update("""
                    INSERT INTO personal_tasks (id, owner_id, preparation_id, title, planned_date, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (owner_id, preparation_id) DO NOTHING
                    """, UUID.randomUUID(), ownerId, preparationId, preparation.title(),
                    LocalDate.ofInstant(now, SEOUL), Timestamp.from(now)) == 1;
        }
        var task = jdbc.query(SELECT_PERSONAL_TASK + "WHERE t.owner_id = ? AND t.preparation_id = ?",
                TodayService::personalTask, ownerId, preparationId).stream().findFirst().orElseThrow(
                () -> new ApiFailure(INVALID_MEETING_STATE, "마무리되거나 취소된 회차의 준비는 새로 담을 수 없어요."));
        return new CapturedTask(task, created);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PersonalTask update(UUID taskId, UUID ownerId, PersonalTaskWrite request) {
        int updated = jdbc.update("""
                UPDATE personal_tasks
                SET completed_at = CASE CAST(? AS boolean)
                        WHEN true THEN COALESCE(completed_at, ?)
                        WHEN false THEN NULL
                        ELSE completed_at END,
                    memo = CASE WHEN ? THEN ? ELSE memo END,
                    version = version + 1
                WHERE id = ? AND owner_id = ? AND version = ?
                """, request.isCompleted(), Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)),
                request.hasMemo(), request.memo(), taskId, ownerId, request.expectedVersion());

        var task = getTask(taskId, ownerId);
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return task;
    }

    public PersonalTask getTask(UUID taskId, UUID ownerId) {
        return jdbc.query(SELECT_PERSONAL_TASK + "WHERE t.id = ? AND t.owner_id = ?",
                TodayService::personalTask, taskId, ownerId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static PersonalTask personalTask(ResultSet row, int index) throws SQLException {
        UUID preparationId = row.getObject("preparation_id", UUID.class);
        TaskSource source = preparationId == null ? null : new TaskSource(row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), preparationId, row.getString("status"));
        return new PersonalTask(row.getObject("id", UUID.class), row.getString("title"),
                row.getObject("planned_date", LocalDate.class), readTime(row, "due_at"), readTime(row, "completed_at"),
                row.getString("memo"), row.getInt("version"), source);
    }

    private static Instant readTime(ResultSet row, String column) throws SQLException {
        Timestamp timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    record Today(LocalDate date, String timeZone, List<TodayMeeting> meetings, List<PersonalTask> tasks) {
    }

    record TodayMeeting(UUID id, UUID teamId, String title, Instant startsAt) {
    }

    record PersonalTask(UUID id, String title, LocalDate plannedDate, Instant dueAt, Instant completedAt,
            String memo, int version, TaskSource source) {
    }

    record TaskSource(UUID teamId, UUID meetingId, UUID preparationId, String meetingStatus) {
    }

    private record Preparation(String title, UUID assigneeMembershipId, boolean meetingOpen) {
    }

    record CapturedTask(PersonalTask task, boolean created) {
    }
}
