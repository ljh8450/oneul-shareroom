package com.oneul.shareroom.today.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.TemporalAdjusters;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;
import static com.oneul.shareroom.today.application.Routines.SEOUL;

@Service
public class Reflections {
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TodayService today;
    private final WriteRequests writes;
    private final ObjectMapper json;

    Reflections(JdbcTemplate jdbc, Clock clock, TodayService today, WriteRequests writes, ObjectMapper json) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.today = today;
        this.writes = writes;
        this.json = json;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View view(UUID owner, LocalDate date) {
        var saved = find(owner, date);
        var moved = saved == null ? new HashSet<UUID>() : new HashSet<>(saved.movedTaskIds());
        var candidates = today.day(owner, date).tasks().stream()
                .filter(task -> task.completedAt() == null && !moved.contains(task.id())).toList();
        return new View(saved, candidates);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Reflection get(UUID owner, LocalDate date) {
        var saved = find(owner, date);
        if (saved == null) throw new ApiFailure(NOT_FOUND);
        return saved;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Reflection save(UUID owner, LocalDate date, UUID key, Plan plan) {
        if (date.isAfter(LocalDate.ofInstant(clock.instant(), SEOUL)) || !plan.targetDate().isAfter(date)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        Routines.lockOwner(jdbc, owner);
        UUID id = UUID.randomUUID();
        if (writes.claimSingle(owner, "saveReflection", key, date + "\n" + json.writeValueAsString(plan), id).isPresent()) {
            return get(owner, date);
        }
        var eligible = new HashSet<>(today.day(owner, date).tasks().stream().filter(task -> task.completedAt() == null)
                .map(PersonalTask::id).toList());
        UUID reflectionId = jdbc.queryForObject("""
                INSERT INTO reflections (id, owner_id, reflection_date, target_date, note, updated_at) VALUES (?, ?, ?, ?, ?, ?)
                ON CONFLICT (owner_id, reflection_date) DO UPDATE
                SET target_date = EXCLUDED.target_date, note = EXCLUDED.note, updated_at = EXCLUDED.updated_at RETURNING id
                """, UUID.class, id, owner, date, plan.targetDate(), plan.note(), Timestamp.from(clock.instant()));
        var alreadyMoved = new HashSet<>(movedIds(reflectionId));
        for (var move : plan.moveTasks().stream().sorted(java.util.Comparator.comparing(Move::taskId)).toList()) {
            if (alreadyMoved.contains(move.taskId())) continue;
            today.getTask(move.taskId(), owner);
            if (!eligible.contains(move.taskId()) || jdbc.update("""
                    UPDATE personal_tasks SET planned_date = ?, version = version + 1
                    WHERE id = ? AND owner_id = ? AND completed_at IS NULL AND deleted_at IS NULL AND version = ?
                    """, plan.targetDate(), move.taskId(), owner, move.expectedVersion()) != 1) {
                throw new ApiFailure(VERSION_CONFLICT);
            }
            jdbc.update("INSERT INTO reflection_moves (reflection_id, task_id, target_date) VALUES (?, ?, ?)",
                    reflectionId, move.taskId(), plan.targetDate());
        }
        return get(owner, date);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Week week(UUID owner, LocalDate date) {
        LocalDate start = date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY));
        LocalDate end = start.plusDays(7);
        var days = jdbc.query("""
                WITH days AS (SELECT (?::date + n) AS day FROM generate_series(0, 6) AS n),
                plans AS (SELECT planned_date, count(*) AS total FROM personal_tasks
                    WHERE owner_id = ? AND deleted_at IS NULL AND planned_date >= ? AND planned_date < ? GROUP BY planned_date),
                completions AS (SELECT (completed_at AT TIME ZONE 'Asia/Seoul')::date AS done_date, count(*) AS total
                    FROM personal_tasks WHERE owner_id = ? AND completed_at >= ? AND completed_at < ? GROUP BY done_date),
                routines AS (SELECT e.routine_date, count(*) AS total FROM routine_entries e JOIN routine_days d
                    ON d.owner_id = e.owner_id AND d.routine_date = e.routine_date AND d.template_id = e.template_id
                    WHERE e.owner_id = ? AND e.status = 'DONE' AND e.routine_date >= ? AND e.routine_date < ? GROUP BY e.routine_date)
                SELECT day, COALESCE(plans.total, 0) AS planned, COALESCE(completions.total, 0) AS completed,
                    COALESCE(routines.total, 0) AS routine_completed FROM days LEFT JOIN plans ON plans.planned_date = day
                LEFT JOIN completions ON completions.done_date = day LEFT JOIN routines ON routines.routine_date = day ORDER BY day
                """, (row, index) -> new Count(row.getObject("day", LocalDate.class), row.getLong("planned"),
                row.getLong("completed"), row.getLong("routine_completed")), start, owner, start, end, owner,
                Timestamp.from(start.atStartOfDay(SEOUL).toInstant()), Timestamp.from(end.atStartOfDay(SEOUL).toInstant()), owner, start, end);
        return new Week(start, end, days);
    }

    private Reflection find(UUID owner, LocalDate date) {
        return jdbc.query("""
                SELECT id, note, target_date, updated_at FROM reflections WHERE owner_id = ? AND reflection_date = ?
                """, (row, index) -> new Saved(row.getObject("id", UUID.class), row.getString("note"),
                row.getObject("target_date", LocalDate.class), row.getTimestamp("updated_at").toInstant()), owner, date)
                .stream().findFirst().map(saved -> new Reflection(date, saved.note(), saved.target(), movedIds(saved.id()), saved.updated())).orElse(null);
    }

    private List<UUID> movedIds(UUID reflectionId) {
        return jdbc.queryForList("SELECT task_id FROM reflection_moves WHERE reflection_id = ? ORDER BY task_id", UUID.class, reflectionId);
    }

    public record Move(UUID taskId, int expectedVersion) {}
    public record Plan(String note, LocalDate targetDate, List<Move> moveTasks) {}
    public record Reflection(LocalDate date, String note, LocalDate targetDate, List<UUID> movedTaskIds, Instant updatedAt) {}
    public record View(Reflection reflection, List<PersonalTask> candidates) {}
    public record Count(LocalDate date, long planned, long completed, long routineCompleted) {}
    public record Week(LocalDate weekStart, LocalDate weekEndExclusive, List<Count> days) {}
    private record Saved(UUID id, String note, LocalDate target, Instant updated) {}
}
