package com.oneul.shareroom.today.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.account.application.AccountService.Profile;
import com.oneul.shareroom.account.infrastructure.SessionProfiles;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.today.domain.PlannerChanges.TaskPatch;
import com.oneul.shareroom.today.domain.PlannerChanges.TaskPlan;
import com.oneul.shareroom.today.domain.PlannerChanges.TaskUpdate;
import com.oneul.shareroom.today.domain.PlannerDay.CalendarDay;
import com.oneul.shareroom.today.domain.PlannerDay.DayStats;
import com.oneul.shareroom.today.domain.PlannerDay.Event;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import com.oneul.shareroom.today.domain.PlannerDay.ReflectionPreview;
import com.oneul.shareroom.today.domain.PlannerDay.TaskList;
import com.oneul.shareroom.today.domain.PlannerDay.TaskSource;
import com.oneul.shareroom.today.domain.PlannerDay.TaskState;
import com.oneul.shareroom.today.domain.PlannerDay.TodayMeeting;
import com.oneul.shareroom.today.domain.PlannerDay.UnplannedPage;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterUtils;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class PlannerRepository {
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
    private final JdbcClient queries;

    PlannerRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
    }

    // Both calendars use the same half-open Seoul days and active memberships.
    private JdbcClient.StatementSpec calendar(UUID ownerId, LocalDate firstDay, LocalDate lastDay, String projection) {
        return queries.sql("""
                WITH dates AS (
                    SELECT day, day::timestamp AT TIME ZONE 'Asia/Seoul' AS lo,
                           (day + 1)::timestamp AT TIME ZONE 'Asia/Seoul' AS hi
                    FROM (SELECT CAST(:firstDay AS date) + n AS day
                          FROM generate_series(0, CAST(:lastDay AS date) - CAST(:firstDay AS date)) AS n) days
                ), entries AS (
                    SELECT id, title, starts_at, ends_at FROM personal_events
                    WHERE owner_id = :owner AND starts_at < :end AND (starts_at >= :start OR ends_at > :start)
                    UNION ALL
                    SELECT m.id, m.title, m.starts_at, NULL FROM visible_team_meetings m
                    JOIN memberships member ON member.team_id = m.team_id
                    WHERE member.account_id = :owner AND member.revoked_at IS NULL AND m.status = 'SCHEDULED'
                        AND m.starts_at >= :start AND m.starts_at < :end
                ), schedules AS (
                    SELECT d.day, COUNT(*) AS entry_count, (array_agg(e.title ORDER BY e.starts_at, e.id))[1] AS first_title
                    FROM dates d JOIN entries e ON e.starts_at < d.hi AND (e.starts_at >= d.lo OR e.ends_at > d.lo)
                    GROUP BY d.day
                )
                """ + projection).param("owner", ownerId).param("firstDay", firstDay).param("lastDay", lastDay)
                .param("start", Timestamp.from(firstDay.atStartOfDay(SEOUL).toInstant()))
                .param("end", Timestamp.from(lastDay.plusDays(1).atStartOfDay(SEOUL).toInstant()));
    }

    public List<CalendarDay> month(UUID ownerId, LocalDate firstDay) {
        return calendar(ownerId, firstDay, firstDay.withDayOfMonth(firstDay.lengthOfMonth()),
                "SELECT * FROM schedules ORDER BY day")
                .query((row, index) -> new CalendarDay(row.getObject("day", LocalDate.class),
                        row.getLong("entry_count"), row.getString("first_title"))).list();
    }

    // Aggregate each source before joining: a meeting or timer must never multiply
    // a day's task count. A single snapshot includes empty days and note-only days.
    public List<DayStats> dashboard(UUID owner, LocalDate firstDay, LocalDate lastDay, Instant now) {
        return calendar(owner, firstDay, lastDay, """
                , tasks AS (
                    SELECT planned_date AS day, count(*) AS total, count(completed_at) AS done
                    FROM personal_tasks
                    WHERE owner_id = :owner AND deleted_at IS NULL AND planned_date BETWEEN :firstDay AND :lastDay
                    GROUP BY planned_date
                ), routines AS (
                    SELECT e.routine_date AS day, count(*) AS completed
                    FROM routine_entries e JOIN routine_days d USING (owner_id, routine_date, template_id)
                    WHERE e.owner_id = :owner AND e.status = 'DONE' AND e.routine_date BETWEEN :firstDay AND :lastDay
                    GROUP BY e.routine_date
                ), focus AS (
                    SELECT d.day, floor(sum(extract(epoch FROM
                           least(i.ends_at, d.hi, :asOf) - greatest(i.started_at, d.lo))))::bigint AS seconds
                    FROM dates d JOIN study_intervals i ON i.account_id = :owner AND i.ends_at > d.lo
                        AND i.started_at < least(d.hi, :asOf)
                    WHERE d.lo < :asOf
                    GROUP BY d.day
                )
                SELECT d.day, t.total, t.done, s.entry_count, s.first_title, r.completed, f.seconds,
                       note.note, note.updated_at
                FROM dates d
                LEFT JOIN tasks t ON t.day = d.day
                LEFT JOIN schedules s ON s.day = d.day
                LEFT JOIN routines r ON r.day = d.day
                LEFT JOIN focus f ON f.day = d.day
                LEFT JOIN reflections note ON note.owner_id = :owner AND note.reflection_date = d.day
                ORDER BY d.day
                """).param("asOf", Timestamp.from(now)).query((row, index) -> {
            var updated = readTime(row, "updated_at");
            var reflection = updated == null ? null : new ReflectionPreview(row.getString("note"), updated);
            return new DayStats(row.getObject("day", LocalDate.class), row.getLong("total"), row.getLong("done"),
                    row.getLong("entry_count"), row.getString("first_title"), row.getLong("completed"),
                    row.getLong("seconds"), reflection);
        }).list();
    }

    private static final String UNPLANNED = SELECT_PERSONAL_TASK + """
            WHERE t.owner_id=:owner AND t.deleted_at IS NULL AND t.planned_date IS NULL AND t.due_at IS NULL
            """;
    private static final String UNPLANNED_ORDER = " ORDER BY (t.completed_at IS NOT NULL),t.created_at,t.id";
    private static final String DAY_TASKS = SELECT_PERSONAL_TASK + """
            WHERE t.owner_id = :owner AND t.deleted_at IS NULL AND (
                t.planned_date = :date OR (%s >= :start AND %s < :end)
                OR (:includeOpen AND t.preparation_id IS NOT NULL
                    AND (t.completed_at IS NULL OR (t.completed_at >= :start AND t.completed_at < :end))))
            """.formatted(TASK_DUE, TASK_DUE);
    private static final String TASK_ORDER = "(completed_at IS NOT NULL), created_at, id";
    private static final String OPEN_PLANNED_TASKS = DAY_TASKS + "AND t.completed_at IS NULL ORDER BY " + TASK_ORDER;

    // Keep all four sections on one PostgreSQL statement snapshot. A capture can belong in
    // both task lists. Use UNION ALL so it appears in each, with the original sort keys.
    private static final String DAY_SECTIONS = """
            tasks AS (
                %s
            ), waiting AS (
                %s LIMIT :pageLimit
            ), agenda AS (
                SELECT 'task' AS section, tasks.*, NULL::timestamptz AS ends_at FROM tasks
                UNION ALL
                SELECT 'waiting', waiting.*, NULL FROM waiting
                UNION ALL
                SELECT 'meeting', m.id, m.title, m.starts_at, NULL, NULL, NULL, NULL, NULL,
                    m.team_id, NULL, NULL, NULL, NULL, NULL
                FROM visible_team_meetings m
                JOIN memberships member ON member.team_id = m.team_id
                WHERE member.account_id = :owner AND member.revoked_at IS NULL AND m.status = 'SCHEDULED'
                    AND m.starts_at >= :start AND m.starts_at < :end
                UNION ALL
                SELECT 'event', id, title, starts_at, NULL, NULL, memo, version, NULL,
                    NULL, NULL, NULL, NULL, NULL, ends_at
                FROM personal_events
                WHERE owner_id = :owner AND starts_at < :end AND (starts_at >= :start OR ends_at > :start)
            )
            """.formatted(DAY_TASKS, UNPLANNED + UNPLANNED_ORDER);
    private static final String DAY_ORDER = "ORDER BY section, " + TASK_ORDER;
    private static final String DAY = "WITH " + DAY_SECTIONS + " SELECT * FROM agenda " + DAY_ORDER;
    // No viewer produces zero rows. An empty day keeps its verified viewer. Attach
    // the profile only to the first row, even for long schedules and task lists.
    private static final String ENTRY = """
            WITH viewer AS MATERIALIZED (%s), %s,
            numbered AS (
                SELECT agenda.*, row_number() OVER (%s) AS position
                FROM viewer LEFT JOIN agenda ON true
            )
            SELECT viewer.*, numbered.* FROM numbered LEFT JOIN viewer ON numbered.position = 1
            ORDER BY numbered.position
            """.formatted(SessionProfiles.PROFILE_BY_OWNER, DAY_SECTIONS, DAY_ORDER);

    public record DayRows(List<TodayMeeting> meetings, List<PersonalTask> tasks, List<Event> events,
                          UnplannedPage unplanned) {}

    public record Entry(Profile profile, DayRows day) {}

    public Optional<Entry> entry(UUID ownerId, LocalDate date) {
        return dayQuery(ENTRY, ownerId, date, true, true).query(rs -> {
            if (!rs.next()) return Optional.empty();
            var profile = SessionProfiles.readProfile(rs);
            return Optional.of(new Entry(profile, readDay(rs, true, rs.getString("section") != null)));
        });
    }

    public DayRows dayRows(UUID ownerId, LocalDate date, boolean includeOpenPreparations, boolean paged) {
        return dayQuery(DAY, ownerId, date, includeOpenPreparations, paged)
                .query(rs -> { return readDay(rs, paged, rs.next()); });
    }

    public List<PersonalTask> openPlannedTasks(UUID ownerId, LocalDate date) {
        return openRead(ownerId, date).read(jdbc);
    }

    /** Match the actual Today list, including captured preparations and effective due dates. */
    public boolean lockDayTask(UUID ownerId, UUID taskId, LocalDate date) {
        return datedQuery(DAY_TASKS + " AND t.id = :taskId FOR SHARE OF t", ownerId, date, true)
                .param("taskId", taskId).query(rows -> { return rows.next(); });
    }

    /** Validate one goal in a single round trip, without sending task titles or notes to the app. */
    public boolean lockDayTasks(UUID ownerId, Set<UUID> taskIds, LocalDate date) {
        if (taskIds.isEmpty()) return true;
        String sql = "SELECT count(*) FROM (" + DAY_TASKS + " AND t.id IN (:ids) ORDER BY t.id FOR SHARE OF t) eligible";
        return datedQuery(sql, ownerId, date, true).param("ids", taskIds).query(Integer.class).single() == taskIds.size();
    }

    public PreparedRead<List<PersonalTask>> openRead(UUID ownerId, LocalDate date) {
        Timestamp start = Timestamp.from(date.atStartOfDay(SEOUL).toInstant());
        Timestamp end = Timestamp.from(date.plusDays(1).atStartOfDay(SEOUL).toInstant());
        var parameters = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("owner", ownerId).addValue("date", date).addValue("start", start)
                .addValue("end", end).addValue("includeOpen", false);
        var query = NamedParameterUtils.parseSqlStatement(OPEN_PLANNED_TASKS);
        return PreparedRead.rows(NamedParameterUtils.substituteNamedParameters(query, parameters),
                PlannerRepository::personalTask, NamedParameterUtils.buildValueArray(query, parameters, null));
    }

    private JdbcClient.StatementSpec dayQuery(String sql, UUID ownerId, LocalDate date,
                                               boolean includeOpenPreparations, boolean paged) {
        return datedQuery(sql, ownerId, date, includeOpenPreparations)
                .param("pageLimit", paged ? 21 : null, java.sql.Types.INTEGER);
    }

    private JdbcClient.StatementSpec datedQuery(String sql, UUID ownerId, LocalDate date,
                                                boolean includeOpenPreparations) {
        Timestamp start = Timestamp.from(date.atStartOfDay(SEOUL).toInstant());
        Timestamp end = Timestamp.from(date.plusDays(1).atStartOfDay(SEOUL).toInstant());
        return queries.sql(sql).param("owner", ownerId).param("date", date)
                .param("start", start).param("end", end).param("includeOpen", includeOpenPreparations);
    }

    private static DayRows readDay(ResultSet rs, boolean paged, boolean hasRow) throws SQLException {
        var meetings = new ArrayList<TodayMeeting>();
        var tasks = new ArrayList<PersonalTask>();
        var events = new ArrayList<Event>();
        var waiting = new ArrayList<UnplannedRow>();
        while (hasRow) {
            var created = rs.getTimestamp("created_at").toInstant();
            switch (rs.getString("section")) {
                case "task" -> tasks.add(personalTask(rs, 0));
                case "waiting" -> waiting.add(new UnplannedRow(personalTask(rs, 0), created));
                case "meeting" -> meetings.add(new TodayMeeting(rs.getObject("id", UUID.class),
                        rs.getObject("team_id", UUID.class), rs.getString("title"), created));
                case "event" -> events.add(new Event(rs.getObject("id", UUID.class), rs.getString("title"),
                        created, readTime(rs, "ends_at"), rs.getString("memo"), rs.getInt("version")));
                default -> throw new SQLException("Unexpected planner section");
            }
            hasRow = rs.next();
        }
        return new DayRows(meetings, tasks, events, paged ? page(waiting) :
                new UnplannedPage(waiting.stream().map(UnplannedRow::task).toList(), null));
    }

    public UnplannedPage unplannedPage(UUID owner, String cursor) {
        var sql = queries.sql(UNPLANNED
                + (cursor == null ? "" : " AND ((t.completed_at IS NOT NULL),t.created_at,t.id) > (:done,:created,:id)")
                + UNPLANNED_ORDER + " LIMIT 21").param("owner", owner);
        if (cursor != null) {
            var after = UnplannedCursor.parse(cursor);
            sql = sql.param("done", after.done()).param("created", Timestamp.from(after.created())).param("id", after.id());
        }
        var rows = sql.query((r,n) -> new UnplannedRow(personalTask(r,n), r.getTimestamp("created_at").toInstant())).list();
        return page(rows);
    }

    private static UnplannedPage page(List<UnplannedRow> rows) {
        var items = rows.stream().limit(20).map(UnplannedRow::task).toList();
        String next = null;
        if (rows.size() > 20) {
            var last = rows.get(19);
            next = (last.task().completedAt() == null ? "0" : "1") + "~" + last.created() + "~" + last.task().id();
        }
        return new UnplannedPage(items, next);
    }

    private record UnplannedRow(PersonalTask task, Instant created) {}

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

    public TaskList listTasks(UUID ownerId, UUID cursor, int limit, TaskState state) {
        var items = jdbc.query(SELECT_PERSONAL_TASK + """
                WHERE t.owner_id = ? AND t.deleted_at IS NULL AND (CAST(? AS uuid) IS NULL OR t.id > ?)
                    AND (CAST(? AS boolean) IS NULL OR (t.completed_at IS NOT NULL) = ?)
                ORDER BY t.id LIMIT ?
                """, PlannerRepository::personalTask, ownerId, cursor, cursor,
                state == null ? null : state == TaskState.DONE, state == null ? null : state == TaskState.DONE, limit + 1);
        var page = items.stream().limit(limit).toList();
        return new TaskList(page, items.size() > limit ? page.getLast().id() : null);
    }

    public void insertTask(UUID id, UUID ownerId, TaskPlan plan, Instant now) {
        jdbc.update("""
                INSERT INTO personal_tasks (id, owner_id, title, planned_date, due_at, memo, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, ownerId, plan.title(), plan.plannedDate(), timestamp(plan.dueAt()), plan.memo(),
                timestamp(now));
    }

    public int updateManualTask(UUID id, UUID ownerId, TaskUpdate request, Instant now) {
        var plan = request.plan();
        return jdbc.update("""
                UPDATE personal_tasks SET title = ?, planned_date = ?, due_at = ?, memo = ?, version = version + 1,
                    completed_at = CASE WHEN ? THEN COALESCE(completed_at, ?) ELSE NULL END
                WHERE id = ? AND owner_id = ? AND preparation_id IS NULL AND deleted_at IS NULL AND version = ?
                """, plan.title(), plan.plannedDate(), timestamp(plan.dueAt()), plan.memo(), request.completed(),
                timestamp(now), id, ownerId, request.version());
    }

    public int deleteManualTask(UUID id, UUID ownerId, int version, Instant now) {
        return jdbc.update("""
                UPDATE personal_tasks SET deleted_at = ?, version = version + 1
                WHERE id = ? AND owner_id = ? AND preparation_id IS NULL AND deleted_at IS NULL AND version = ?
                """, timestamp(now), id, ownerId, version);
    }

    public Preparation preparation(UUID teamId, UUID meetingId, UUID preparationId) {
        return jdbc.query("""
                SELECT p.title, p.assignee_membership_id, m.status IN ('UNSCHEDULED', 'SCHEDULED') AS meeting_open
                FROM preparations p JOIN visible_team_meetings m ON m.team_id = p.team_id AND m.id = p.meeting_id
                WHERE p.team_id = ? AND p.meeting_id = ? AND p.id = ? AND p.revoked_at IS NULL
                """, (row, index) -> new Preparation(row.getString("title"),
                row.getObject("assignee_membership_id", UUID.class), row.getBoolean("meeting_open")),
                teamId, meetingId, preparationId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public boolean insertCapturedTask(UUID ownerId, UUID preparationId, String title, Instant now) {
        return jdbc.update("""
                INSERT INTO personal_tasks (id, owner_id, preparation_id, title, planned_date, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (owner_id, preparation_id) DO NOTHING
                """, UUID.randomUUID(), ownerId, preparationId, title,
                LocalDate.ofInstant(now, SEOUL), Timestamp.from(now)) == 1;
    }

    public Optional<PersonalTask> capturedTask(UUID ownerId, UUID preparationId) {
        return jdbc.query(SELECT_PERSONAL_TASK + "WHERE t.owner_id = ? AND t.preparation_id = ?",
                PlannerRepository::personalTask, ownerId, preparationId).stream().findFirst();
    }

    public int updateTask(UUID taskId, UUID ownerId, TaskPatch request, Instant now) {
        return jdbc.update("""
                UPDATE personal_tasks
                SET completed_at = CASE CAST(? AS boolean)
                        WHEN true THEN COALESCE(completed_at, ?)
                        WHEN false THEN NULL
                        ELSE completed_at END,
                    memo = CASE WHEN ? THEN ? ELSE memo END,
                    version = version + 1
                WHERE id = ? AND owner_id = ? AND deleted_at IS NULL AND version = ?
                """, request.isCompleted(), Timestamp.from(now),
                request.hasMemo(), request.memo(), taskId, ownerId, request.expectedVersion());
    }

    public PersonalTask getTask(UUID taskId, UUID ownerId) {
        return jdbc.query(SELECT_PERSONAL_TASK + "WHERE t.id = ? AND t.owner_id = ? AND t.deleted_at IS NULL",
                PlannerRepository::personalTask, taskId, ownerId).stream().findFirst()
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

    public record Preparation(String title, UUID assigneeMembershipId, boolean meetingOpen) {
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }
}
