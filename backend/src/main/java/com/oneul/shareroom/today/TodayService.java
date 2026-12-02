package com.oneul.shareroom.today;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
class TodayService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    private final JdbcTemplate jdbc;
    private final Clock clock;

    TodayService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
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

        var tasks = jdbc.query("""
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
                WHERE t.owner_id = ? AND (t.completed_at IS NULL OR (t.completed_at >= ? AND t.completed_at < ?))
                ORDER BY (t.completed_at IS NOT NULL), t.created_at, t.id
                """, TodayService::personalTask, ownerId, start, end);
        return new Today(date, SEOUL.getId(), meetings, tasks);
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
}
