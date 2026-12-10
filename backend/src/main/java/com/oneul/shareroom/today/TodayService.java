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
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.entitlement.UsageMetrics;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;
import static com.oneul.shareroom.today.PersonalEvents.timestamp;

@Service
public class TodayService {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final String TASK_DUE = "COALESCE(t.due_at, source.due_at)";
    private static final String SELECT_PERSONAL_TASK = """
            SELECT t.id, t.title, t.created_at, t.planned_date, t.completed_at, t.memo, t.version,
                   CASE WHEN t.preparation_id IS NOT NULL THEN (t.created_at AT TIME ZONE 'Asia/Seoul')::date END AS captured_date,
                   source.team_id, source.meeting_id, source.preparation_id, source.status, %s AS due_at
            FROM personal_tasks t
            LEFT JOIN (
                SELECT member.account_id, p.team_id, p.meeting_id, p.id AS preparation_id, m.status,
                       CASE WHEN p.due_kind = 'FIXED' THEN p.fixed_due_at
                            WHEN m.status <> 'CANCELED' THEN m.starts_at END AS due_at
                FROM preparations p
                JOIN visible_team_meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                JOIN memberships member ON member.team_id = p.team_id AND member.revoked_at IS NULL
                WHERE p.revoked_at IS NULL
            ) source ON source.preparation_id = t.preparation_id AND source.account_id = t.owner_id
            """.formatted(TASK_DUE);

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final PersonalEvents events;
    private final WriteRequests writes;
    private final JdbcClient queries;
    private final Clock clock;
    private final UsageMetrics metrics;

    TodayService(JdbcTemplate jdbc, TeamService teams, PersonalEvents events, WriteRequests writes, Clock clock,
            UsageMetrics metrics) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.events = events;
        this.writes = writes;
        this.queries = JdbcClient.create(jdbc);
        this.clock = clock;
        this.metrics = metrics;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Today get(UUID ownerId, boolean pagedUnplanned) {
        return readDay(ownerId, LocalDate.ofInstant(clock.instant(), SEOUL), true, pagedUnplanned);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Today day(UUID ownerId, LocalDate date) {
        return readDay(ownerId, date, false, true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Today day(UUID ownerId, LocalDate date, boolean pagedUnplanned) {
        return readDay(ownerId, date, false, pagedUnplanned);
    }

    record CalendarDay(LocalDate date, long count, String firstTitle) {}

    @Transactional(readOnly = true)
    public List<CalendarDay> month(UUID ownerId, LocalDate firstDay) {
        return queries.sql("""
                WITH dates AS (
                    SELECT CAST(:firstDay AS date) + offset_day AS day
                    FROM generate_series(0, :lastOffset) AS offset_day
                ), entries AS (
                    SELECT id, title, starts_at, ends_at FROM personal_events
                    WHERE owner_id = :owner AND starts_at < :end AND (starts_at >= :start OR ends_at > :start)
                    UNION ALL
                    SELECT m.id, m.title, m.starts_at, NULL FROM visible_team_meetings m
                    JOIN memberships member ON member.team_id = m.team_id
                    WHERE member.account_id = :owner AND member.revoked_at IS NULL AND m.status = 'SCHEDULED'
                        AND m.starts_at >= :start AND m.starts_at < :end
                )
                SELECT d.day, COUNT(*) AS entry_count, (array_agg(e.title ORDER BY e.starts_at, e.id))[1] AS first_title
                FROM dates d JOIN entries e ON e.starts_at < ((d.day + 1)::timestamp AT TIME ZONE 'Asia/Seoul')
                    AND (e.starts_at >= (d.day::timestamp AT TIME ZONE 'Asia/Seoul')
                        OR e.ends_at > (d.day::timestamp AT TIME ZONE 'Asia/Seoul'))
                GROUP BY d.day ORDER BY d.day
                """).param("owner", ownerId).param("firstDay", firstDay).param("lastOffset", firstDay.lengthOfMonth() - 1)
                .param("start", Timestamp.from(firstDay.atStartOfDay(SEOUL).toInstant()))
                .param("end", Timestamp.from(firstDay.plusMonths(1).atStartOfDay(SEOUL).toInstant()))
                .query((row, index) -> new CalendarDay(row.getObject("day", LocalDate.class),
                        row.getLong("entry_count"), row.getString("first_title"))).list();
    }

    private Today readDay(UUID ownerId, LocalDate date, boolean includeOpenPreparations, boolean pagedUnplanned) {
        Timestamp start = Timestamp.from(date.atStartOfDay(SEOUL).toInstant());
        Timestamp end = Timestamp.from(date.plusDays(1).atStartOfDay(SEOUL).toInstant());

        var meetings = jdbc.query("""
                SELECT m.id, m.team_id, m.title, m.starts_at
                FROM visible_team_meetings m
                JOIN memberships member ON member.team_id = m.team_id
                WHERE member.account_id = ? AND member.revoked_at IS NULL AND m.status = 'SCHEDULED'
                    AND m.starts_at >= ? AND m.starts_at < ?
                ORDER BY m.starts_at, m.id
                """, (row, index) -> new TodayMeeting(row.getObject("id", UUID.class),
                row.getObject("team_id", UUID.class), row.getString("title"), row.getTimestamp("starts_at").toInstant()),
                ownerId, start, end);

        var tasks = queries.sql(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id = :owner AND t.deleted_at IS NULL AND (
                    t.planned_date = :date OR (%1$s >= :start AND %1$s < :end)
                    OR (:includeOpen AND t.preparation_id IS NOT NULL
                        AND (t.completed_at IS NULL OR (t.completed_at >= :start AND t.completed_at < :end))))
                ORDER BY (t.completed_at IS NOT NULL), t.created_at, t.id
                """.formatted(TASK_DUE)).param("owner", ownerId).param("date", date)
                .param("start", start).param("end", end).param("includeOpen", includeOpenPreparations)
                .query(TodayService::personalTask).list();
        var page = pagedUnplanned ? unplannedPage(ownerId, null) : null;
        var unplanned = page != null ? page.items() : allUnplanned(ownerId);
        var planned = tasks.stream().filter(task -> date.equals(task.plannedDate())
                || (task.dueAt() != null && date.equals(LocalDate.ofInstant(task.dueAt(), SEOUL)))).toList();
        return new Today(date, SEOUL.getId(), meetings, tasks, events.list(ownerId, start, end), unplanned,
                new Progress(planned.size(), planned.stream().filter(task -> task.completedAt() != null).count()),
                page == null ? null : page.nextCursor());
    }

    private List<PersonalTask> allUnplanned(UUID ownerId) {
        var unplanned = jdbc.query(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id = ? AND t.deleted_at IS NULL AND t.planned_date IS NULL AND t.due_at IS NULL
                ORDER BY (t.completed_at IS NOT NULL), t.created_at, t.id
                """, TodayService::personalTask, ownerId);
        return unplanned;
    }

    @Transactional(readOnly = true)
    public UnplannedPage unplannedPage(UUID owner, String cursor) {
        var sql = queries.sql(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id=:owner AND t.deleted_at IS NULL AND t.planned_date IS NULL AND t.due_at IS NULL
                """ + (cursor == null ? "" : " AND ((t.completed_at IS NOT NULL),t.created_at,t.id) > (:done,:created,:id)")
                + " ORDER BY (t.completed_at IS NOT NULL),t.created_at,t.id LIMIT 21").param("owner", owner);
        if (cursor != null) {
            var after = UnplannedCursor.parse(cursor);
            sql = sql.param("done", after.done()).param("created", Timestamp.from(after.created())).param("id", after.id());
        }
        var rows = sql.query((r,n) -> new UnplannedRow(personalTask(r,n), r.getTimestamp("created_at").toInstant())).list();
        var items = rows.stream().limit(20).map(UnplannedRow::task).toList();
        String next = null;
        if (rows.size() > 20) {
            var last = rows.get(19);
            next = (last.task().completedAt() == null ? "0" : "1") + "~" + last.created() + "~" + last.task().id();
        }
        return new UnplannedPage(items, next);
    }

    private record UnplannedRow(PersonalTask task, Instant created) {}
    record UnplannedPage(List<PersonalTask> items, String nextCursor) {}
    private record UnplannedCursor(boolean done, Instant created, UUID id) {
        static UnplannedCursor parse(String value) {
            try {
                String[] parts = value.split("~", -1);
                if (value.length() > 100 || parts.length != 3 || !(parts[0].equals("0") || parts[0].equals("1")))
                    throw new IllegalArgumentException();
                var at = Instant.parse(parts[1]);
                if (at.isBefore(Instant.parse("0001-01-01T00:00:00Z")) || at.isAfter(Instant.parse("9999-12-31T23:59:59.999999Z")))
                    throw new IllegalArgumentException();
                return new UnplannedCursor(parts[0].equals("1"), at, com.oneul.shareroom.api.ApiRequest.parseUuid(parts[2]));
            } catch (java.time.DateTimeException | IllegalArgumentException invalid) {
                throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
            }
        }
    }

    @Transactional(readOnly = true)
    public TaskList listTasks(UUID ownerId, UUID cursor, int limit, TaskState state) {
        var items = jdbc.query(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id = ? AND t.deleted_at IS NULL AND (CAST(? AS uuid) IS NULL OR t.id > ?)
                    AND (CAST(? AS boolean) IS NULL OR (t.completed_at IS NOT NULL) = ?)
                ORDER BY t.id LIMIT ?
                """, TodayService::personalTask, ownerId, cursor, cursor,
                state == null ? null : state == TaskState.DONE, state == null ? null : state == TaskState.DONE, limit + 1);
        var page = items.stream().limit(limit).toList();
        return new TaskList(page, items.size() > limit ? page.getLast().id() : null);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CapturedTask createTask(UUID ownerId, UUID key, PlannerWrite.TaskPlan plan) {
        UUID id = UUID.randomUUID();
        // Length-prefix the free-text fields so distinct writes cannot share a fingerprint.
        String request = plan.title().length() + ":" + plan.title() + "\n" + plan.plannedDate() + "\n" + plan.dueAt()
                + "\n" + (plan.memo() == null ? "-" : ":" + plan.memo());
        var previous = writes.claimSingle(ownerId, "createManualTask", key, request, id);
        if (previous.isPresent()) {
            return new CapturedTask(getTask(previous.get(), ownerId), false);
        }
        jdbc.update("""
                INSERT INTO personal_tasks (id, owner_id, title, planned_date, due_at, memo, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, ownerId, plan.title(), plan.plannedDate(), timestamp(plan.dueAt()), plan.memo(),
                timestamp(clock.instant()));
        return new CapturedTask(getTask(id, ownerId), true);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public UUID createFeedbackTask(UUID ownerId, UUID key, String title, String memo) {
        var plan = new PlannerWrite.TaskPlan(title, LocalDate.ofInstant(clock.instant(), SEOUL), null, memo);
        return createTask(ownerId, key, plan).task().id();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public PersonalTask updateManualTask(UUID id, UUID ownerId, PlannerWrite.TaskUpdate request) {
        var plan = request.plan();
        int updated = jdbc.update("""
                UPDATE personal_tasks SET title = ?, planned_date = ?, due_at = ?, memo = ?, version = version + 1,
                    completed_at = CASE WHEN ? THEN COALESCE(completed_at, ?) ELSE NULL END
                WHERE id = ? AND owner_id = ? AND preparation_id IS NULL AND deleted_at IS NULL AND version = ?
                """, plan.title(), plan.plannedDate(), timestamp(plan.dueAt()), plan.memo(), request.completed(),
                timestamp(clock.instant()), id, ownerId, request.version());
        return checkedManualTask(id, ownerId, updated);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void deleteManualTask(UUID id, UUID ownerId, int version) {
        int updated = jdbc.update("""
                UPDATE personal_tasks SET deleted_at = ?, version = version + 1
                WHERE id = ? AND owner_id = ? AND preparation_id IS NULL AND deleted_at IS NULL AND version = ?
                """, timestamp(clock.instant()), id, ownerId, version);
        if (updated == 0) {
            checkedManualTask(id, ownerId, updated);
        }
    }

    private PersonalTask checkedManualTask(UUID id, UUID ownerId, int updated) {
        var task = getTask(id, ownerId);
        if (task.capturedDate() != null) {
            throw new ApiFailure(NOT_FOUND);
        }
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return task;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CapturedTask capture(UUID teamId, UUID meetingId, UUID preparationId, UUID ownerId) {
        UUID membershipId = teams.lockForMember(teamId, ownerId);
        var preparation = jdbc.query("""
                SELECT p.title, p.assignee_membership_id, m.status IN ('UNSCHEDULED', 'SCHEDULED') AS meeting_open
                FROM preparations p JOIN visible_team_meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                WHERE p.team_id = ? AND p.meeting_id = ? AND p.id = ? AND p.revoked_at IS NULL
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
        if (created) metrics.captured(teamId, task.id());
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
                WHERE id = ? AND owner_id = ? AND deleted_at IS NULL AND version = ?
                """, request.isCompleted(), Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)),
                request.hasMemo(), request.memo(), taskId, ownerId, request.expectedVersion());

        var task = getTask(taskId, ownerId);
        if (updated == 0) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        return task;
    }

    public PersonalTask getTask(UUID taskId, UUID ownerId) {
        return jdbc.query(SELECT_PERSONAL_TASK + "WHERE t.id = ? AND t.owner_id = ? AND t.deleted_at IS NULL",
                TodayService::personalTask, taskId, ownerId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static PersonalTask personalTask(ResultSet row, int index) throws SQLException {
        UUID preparationId = row.getObject("preparation_id", UUID.class);
        TaskSource source = preparationId == null ? null : new TaskSource(row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), preparationId, row.getString("status"));
        return new PersonalTask(row.getObject("id", UUID.class), row.getString("title"),
                row.getObject("planned_date", LocalDate.class), row.getObject("captured_date", LocalDate.class),
                readTime(row, "due_at"), readTime(row, "completed_at"),
                row.getString("memo"), row.getInt("version"), source);
    }

    private static Instant readTime(ResultSet row, String column) throws SQLException {
        Timestamp timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    record Today(LocalDate date, String timeZone, List<TodayMeeting> meetings, List<PersonalTask> tasks,
            List<PersonalEvents.Event> events, List<PersonalTask> unplannedTasks, Progress progress, String unplannedNextCursor) {
    }

    record Progress(int total, long done) {}

    enum TaskState { OPEN, DONE }

    record TaskList(List<PersonalTask> items, UUID nextCursor) {}

    record TodayMeeting(UUID id, UUID teamId, String title, Instant startsAt) {
    }

    record PersonalTask(UUID id, String title, LocalDate plannedDate, LocalDate capturedDate, Instant dueAt, Instant completedAt,
            String memo, int version, TaskSource source) {
    }

    record TaskSource(UUID teamId, UUID meetingId, UUID preparationId, String meetingStatus) {
    }

    private record Preparation(String title, UUID assigneeMembershipId, boolean meetingOpen) {
    }

    record CapturedTask(PersonalTask task, boolean created) {
    }
}
