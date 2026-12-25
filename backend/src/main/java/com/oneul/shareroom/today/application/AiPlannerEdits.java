package com.oneul.shareroom.today.application;

import java.time.*;
import java.util.*;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.ai.domain.AiValues;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.today.domain.PlannerChanges;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
public class AiPlannerEdits {
    public record Edit(UUID id, int version, JsonNode previous) {}

    private final TodayService tasks;
    private final PersonalEvents events;
    private final Routines routines;
    private final Reflections reflections;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    public AiPlannerEdits(
            TodayService tasks,
            PersonalEvents events,
            Routines routines,
            Reflections reflections,
            JdbcTemplate db,
            ObjectMapper json) {
        this.tasks = tasks;
        this.events = events;
        this.routines = routines;
        this.reflections = reflections;
        this.db = db;
        this.json = json;
    }

    public List<Map<String, Object>> candidates(UUID owner, LocalDate date) {
        return candidateRead(owner, date).read(db);
    }

    PreparedRead<List<Map<String, Object>>> candidateRead(UUID owner, LocalDate date) {
        return PreparedRead.maps(
                """
                SELECT r.id,r.title,'ROUTINE' AS resource FROM routine_entries r JOIN routine_days d USING(owner_id,routine_date,template_id)
                WHERE r.owner_id=? AND r.routine_date=?
                UNION ALL SELECT id,'회고 · ' || reflection_date::text,'REFLECTION' FROM reflections WHERE owner_id=? AND reflection_date=?
                """,
                owner,
                date,
                owner,
                date);
    }

    public ObjectNode target(UUID owner, String type, UUID id) {
        var value =
                switch (type) {
                    case "TASK" -> {
                        var task = tasks.getTask(id, owner);
                        if (task.source() != null) throw new ApiFailure(VALIDATION_FAILED);
                        var snapshot = (ObjectNode) json.valueToTree(task);
                        snapshot.put("isCompleted", task.completedAt() != null);
                        yield snapshot;
                    }
                    case "EVENT" -> (ObjectNode) json.valueToTree(events.get(id, owner));
                    case "ROUTINE", "REFLECTION" -> {
                        String sql =
                                type.equals("ROUTINE")
                                        ? """
                    SELECT r.id,r.title,r.version,r.routine_date AS "plannedDate",r.progress_memo AS memo,r.status AS "routineStatus"
                    FROM routine_entries r JOIN routine_days d USING(owner_id,routine_date,template_id) WHERE r.owner_id=? AND r.id=?
                    """
                    : """
                    SELECT id,'회고' AS title,version,reflection_date AS "plannedDate",target_date AS "targetDate",note AS memo
                    FROM reflections WHERE owner_id=? AND id=?
                    """;
                        var values =
                                db.queryForList(
                                        "SELECT to_jsonb(v)::text FROM (" + sql + ") v",
                                        String.class,
                                        owner,
                                        id);
                        if (values.isEmpty()) throw new ApiFailure(NOT_FOUND);
                        yield (ObjectNode) json.readTree(values.getFirst());
                    }
                    default -> throw new ApiFailure(VALIDATION_FAILED);
                };
        value.put("resource", type);
        return value;
    }

    public Edit apply(UUID owner, String type, JsonNode value, JsonNode before, UUID key) {
        String title = AiValues.required(value, "title", 120);
        String note = AiValues.field(value, "note", 1000);
        UUID id = AiValues.id(before, "id");
        int version = before.path("version").asInt(0);
        if (id != null && !type.equals(before.path("resource").asString()))
            throw new ApiFailure(VALIDATION_FAILED);
        return switch (type) {
            case "TASK" -> {
                var plan =
                        new PlannerChanges.TaskPlan(
                                title, date(value), instant(value, "dueAt"), note);
                var saved =
                        id == null
                                ? tasks.createTask(owner, key, plan).task()
                                : tasks.updateManualTask(
                                        id,
                                        owner,
                                        new PlannerChanges.TaskUpdate(
                                                plan,
                                                value.path("isCompleted")
                                                        .asBoolean(
                                                                before.hasNonNull("completedAt")),
                                                version));
                yield new Edit(saved.id(), saved.version(), before);
            }
            case "EVENT" -> {
                Instant start = instant(value, "startsAt");
                if (start == null) throw new ApiFailure(VALIDATION_FAILED);
                Instant end = instant(before, "endsAt");
                if (end != null)
                    end = start.plus(Duration.between(instant(before, "startsAt"), end));
                var plan = new PlannerChanges.EventPlan(title, start, end, note);
                var saved =
                        id == null
                                ? events.create(owner, key, plan).event()
                                : events.update(
                                        id, owner, new PlannerChanges.EventUpdate(plan, version));
                yield new Edit(saved.id(), saved.version(), before);
            }
            case "ROUTINE" -> {
                if (id != null) {
                    var status =
                            enumValue(
                                    Routines.Status.class,
                                    value.path("routineStatus")
                                            .asString(before.path("routineStatus").asString()));
                    var entry =
                            routines.update(
                                    owner,
                                    date(before),
                                    id,
                                    new Routines.Change(
                                            version, title, status, null, false, null, true, note));
                    yield new Edit(id, entry.version(), before);
                }
                var repeat =
                        enumValue(
                                Routines.Repeat.class,
                                value.hasNonNull("repeat")
                                        ? value.get("repeat").asString()
                                        : "DAILY");
                var saved =
                        routines.create(
                                        owner,
                                        key,
                                        title,
                                        List.of(new Routines.Item(null, title, repeat, null, null)))
                                .template();
                yield new Edit(saved.id(), saved.version(), before);
            }
            case "REFLECTION" -> {
                var day = id != null ? date(before) : date(value);
                if (day == null) throw new ApiFailure(VALIDATION_FAILED);
                Routines.lockOwner(db, owner);
                if (id != null) {
                    if (target(owner, type, id).get("version").asInt() != version)
                        throw new ApiFailure(VERSION_CONFLICT);
                    reflections.save(
                            owner,
                            day,
                            key,
                            new Reflections.Plan(
                                    note,
                                    LocalDate.parse(before.get("targetDate").asString()),
                                    List.of()));
                    yield new Edit(id, version + 1, before);
                }
                if (!db.queryForList(
                                "SELECT id FROM reflections WHERE owner_id=? AND reflection_date=?",
                                owner,
                                day)
                        .isEmpty()) throw new ApiFailure(VERSION_CONFLICT);
                reflections.save(
                        owner,
                        day,
                        key,
                        new Reflections.Plan(
                                note == null ? title : note, day.plusDays(1), List.of()));
                UUID saved =
                        db.queryForObject(
                                "SELECT id FROM reflections WHERE owner_id=? AND reflection_date=?",
                                UUID.class,
                                owner,
                                day);
                yield new Edit(saved, 1, before);
            }
            default -> throw new ApiFailure(VALIDATION_FAILED);
        };
    }

    public Edit remove(UUID owner, String type, JsonNode snapshot) {
        UUID id = AiValues.id(snapshot, "id");
        int version = snapshot.get("version").asInt();
        var previous = (ObjectNode) snapshot.deepCopy();
        previous.put("removed", true);
        Routines.lockOwner(db, owner);
        if (type.equals("TASK")) tasks.deleteManualTask(id, owner, version);
        else if (type.equals("EVENT")) events.delete(id, owner, version);
        else throw new ApiFailure(VALIDATION_FAILED);
        return new Edit(id, version + 1, previous);
    }

    public void undo(UUID owner, String type, UUID id, int version, JsonNode before) {
        if (before.path("removed").asBoolean(false)) {
            Routines.lockOwner(db, owner);
            if (type.equals("TASK")) {
                if (db.update(
                                "UPDATE personal_tasks SET deleted_at=NULL,version=version+1 WHERE owner_id=? AND id=? AND deleted_at IS NOT NULL AND version=?",
                                owner,
                                id,
                                version)
                        != 1) throw new ApiFailure(VERSION_CONFLICT);
            } else if (db.update(
                            """
                            INSERT INTO personal_events(id,owner_id,title,starts_at,ends_at,memo,version) VALUES(?,?,?,?,?,?,?)
                            ON CONFLICT(id) DO NOTHING
                            """,
                            id,
                            owner,
                            AiValues.required(before, "title", 120),
                            PersonalEvents.timestamp(instant(before, "startsAt")),
                            PersonalEvents.timestamp(instant(before, "endsAt")),
                            AiValues.field(before, "memo", 1000),
                            version + 1)
                    != 1) throw new ApiFailure(VERSION_CONFLICT);
            return;
        }
        boolean created = AiValues.id(before, "id") == null;
        switch (type) {
            case "TASK" -> {
                if (created) tasks.deleteManualTask(id, owner, version);
                else {
                    tasks.updateManualTask(
                            id,
                            owner,
                            new PlannerChanges.TaskUpdate(
                                    new PlannerChanges.TaskPlan(
                                            before.get("title").asString(),
                                            date(before),
                                            instant(before, "dueAt"),
                                            AiValues.field(before, "memo", 1000)),
                                    before.hasNonNull("completedAt"),
                                    version));
                    if (before.hasNonNull("completedAt"))
                        db.update(
                                "UPDATE personal_tasks SET completed_at=? WHERE id=? AND owner_id=?",
                                java.sql.Timestamp.from(instant(before, "completedAt")),
                                id,
                                owner);
                }
            }
            case "EVENT" -> {
                if (created) events.delete(id, owner, version);
                else
                    events.update(
                            id,
                            owner,
                            new PlannerChanges.EventUpdate(
                                    new PlannerChanges.EventPlan(
                                            before.get("title").asString(),
                                            instant(before, "startsAt"),
                                            instant(before, "endsAt"),
                                            AiValues.field(before, "memo", 1000)),
                                    version));
            }
            case "ROUTINE" -> {
                if (!created) {
                    routines.update(
                            owner,
                            date(before),
                            id,
                            new Routines.Change(
                                    version,
                                    AiValues.required(before, "title", 120),
                                    enumValue(
                                            Routines.Status.class,
                                            before.path("routineStatus").asString()),
                                    null,
                                    false,
                                    null,
                                    true,
                                    AiValues.field(before, "memo", 1000)));
                    return;
                }
                Routines.lockOwner(db, owner);
                if (db.update(
                                """
                                DELETE FROM routine_templates t WHERE id=? AND owner_id=? AND version=?
                                AND NOT EXISTS(SELECT 1 FROM routine_defaults WHERE template_id=t.id)
                                AND NOT EXISTS(SELECT 1 FROM routine_snapshots WHERE template_id=t.id)
                                """,
                                id,
                                owner,
                                version)
                        != 1) throw new ApiFailure(VERSION_CONFLICT);
            }
            case "REFLECTION" -> {
                Routines.lockOwner(db, owner);
                if (!created) {
                    if (target(owner, type, id).get("version").asInt() != version)
                        throw new ApiFailure(VERSION_CONFLICT);
                    reflections.save(
                            owner,
                            date(before),
                            UUID.randomUUID(),
                            new Reflections.Plan(
                                    AiValues.field(before, "memo", 1000),
                                    LocalDate.parse(before.get("targetDate").asString()),
                                    List.of()));
                    return;
                }
                if (db.update(
                                "DELETE FROM reflections WHERE id=? AND owner_id=? AND version=?",
                                id,
                                owner,
                                version)
                        != 1) throw new ApiFailure(VERSION_CONFLICT);
            }
            default -> throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    static Instant instant(JsonNode value, String key) {
        return value.hasNonNull(key) ? timestamp(value.get(key)) : null;
    }

    static LocalDate date(JsonNode value) {
        return value.hasNonNull("plannedDate")
                ? PlannerChanges.date(value.get("plannedDate").asString())
                : null;
    }
}
