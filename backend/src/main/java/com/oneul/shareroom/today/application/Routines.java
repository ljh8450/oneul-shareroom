package com.oneul.shareroom.today.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class Routines {
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private static final TypeReference<List<Item>> ITEMS = new TypeReference<>() {};
    private static final String SELECT_ENTRY = """
            SELECT e.*, recent.routine_date AS recent_date, recent.progress_memo AS recent_memo
            FROM routine_entries e LEFT JOIN LATERAL (
                SELECT prior.routine_date, prior.progress_memo FROM routine_entries prior
                WHERE prior.owner_id = e.owner_id AND prior.template_id = e.template_id
                  AND prior.routine_item_id = e.routine_item_id AND prior.routine_date < e.routine_date
                  AND prior.progress_memo IS NOT NULL
                ORDER BY prior.routine_date DESC LIMIT 1
            ) recent ON true
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;
    private final WriteRequests writes;

    Routines(JdbcTemplate jdbc, ObjectMapper json, Clock clock, WriteRequests writes) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
        this.writes = writes;
    }

    public TemplateList templates(UUID owner) {
        return new TemplateList(jdbc.query("""
                SELECT t.*, d.template_id IS NOT NULL AS is_default FROM routine_templates t
                LEFT JOIN routine_defaults d ON d.owner_id = t.owner_id AND d.template_id = t.id
                WHERE t.owner_id = ? ORDER BY t.title, t.id
                """, this::template, owner));
    }

    @Transactional
    public Created create(UUID owner, UUID key, String title, List<Item> items) {
        lockOwner(jdbc, owner);
        UUID id = UUID.randomUUID();
        var prior = writes.claimSingle(owner, "createRoutineTemplate", key, json.writeValueAsString(List.of(title, items)), id);
        if (prior.isPresent()) return new Created(template(owner, prior.get()), false);
        if (jdbc.queryForObject("SELECT count(*) FROM routine_templates WHERE owner_id = ?", Integer.class, owner) >= 40) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var stored = items.stream().map(item -> new Item(UUID.randomUUID(), item.title(), item.repeat(),
                item.startsLocalTime(), item.quantity())).toList();
        jdbc.update("INSERT INTO routine_templates (id, owner_id, title, items) VALUES (?, ?, ?, CAST(? AS jsonb))",
                id, owner, title, json.writeValueAsString(stored));
        return new Created(new Template(id, title, stored, 1, false), true);
    }

    @Transactional
    public Selection setDefault(UUID owner, UUID id) {
        lockOwner(jdbc, owner);
        if (id == null) {
            jdbc.update("DELETE FROM routine_defaults WHERE owner_id = ?", owner);
        } else {
            template(owner, id);
            jdbc.update("""
                    INSERT INTO routine_defaults (owner_id, template_id) VALUES (?, ?)
                    ON CONFLICT (owner_id) DO UPDATE SET template_id = EXCLUDED.template_id
                    """, owner, id);
        }
        return new Selection(id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Day day(UUID owner, LocalDate date) {
        return day(owner, date, selection(owner, date));
    }

    @Transactional
    public Day prepare(UUID owner, LocalDate date, UUID requested) {
        requireToday(date);
        lockOwner(jdbc, owner);
        UUID active = selection(owner, date);
        if (requested == null && active != null) return day(owner, date, active);
        UUID chosen = requested == null ? jdbc.queryForList("SELECT template_id FROM routine_defaults WHERE owner_id = ?",
                UUID.class, owner).stream().findFirst().orElse(null) : requested;
        if (chosen == null) return day(owner, date, null);
        var template = template(owner, chosen);
        int created = jdbc.update("""
                INSERT INTO routine_snapshots (owner_id, routine_date, template_id) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """, owner, date, chosen);
        if (created == 1) {
            var weekday = date.getDayOfWeek().getValue() <= DayOfWeek.FRIDAY.getValue();
            int position = 0;
            for (var item : template.items()) {
                if (item.repeat() == Repeat.DAILY || weekday) {
                    jdbc.update("""
                            INSERT INTO routine_entries (id, owner_id, routine_date, template_id, routine_item_id, title, position, quantity, starts_local_time)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::time)
                            """, UUID.randomUUID(), owner, date, chosen, item.id(), item.title(), position++, item.quantity(), item.startsLocalTime());
                }
            }
        }
        jdbc.update("""
                INSERT INTO routine_days (owner_id, routine_date, template_id) VALUES (?, ?, ?)
                ON CONFLICT (owner_id, routine_date) DO UPDATE SET template_id = EXCLUDED.template_id
                """, owner, date, chosen);
        return day(owner, date, chosen);
    }

    @Transactional
    public Entry update(UUID owner, LocalDate date, UUID entryId, Change change) {
        requireToday(date);
        lockOwner(jdbc, owner);
        UUID active = selection(owner, date);
        if (active == null) throw new ApiFailure(NOT_FOUND);
        var entries = day(owner, date, active).entries();
        var current = entries.stream().filter(entry -> entry.id().equals(entryId)).findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (current.version() != change.version()) throw new ApiFailure(VERSION_CONFLICT);

        int position = change.position() == null ? current.position() : change.position();
        if (position >= entries.size()) throw new ApiFailure(VALIDATION_FAILED);
        if (position != current.position()) {
            int delta = position < current.position() ? 1 : -1;
            jdbc.update("""
                    UPDATE routine_entries SET position = position + ?, version = version + 1
                    WHERE owner_id = ? AND routine_date = ? AND template_id = ? AND id <> ? AND position BETWEEN ? AND ?
                    """, delta, owner, date, active, entryId, Math.min(position, current.position()), Math.max(position, current.position()));
        }
        jdbc.update("""
                UPDATE routine_entries SET title = ?, position = ?, status = ?, quantity = ?, progress_memo = ?, version = version + 1
                WHERE id = ?
                """, change.title() == null ? current.title() : change.title(), position, (change.status() == null ? current.status() : change.status()).name(),
                change.hasQuantity() ? change.quantity() : current.quantity(),
                change.hasMemo() ? change.memo() : current.progressMemo(), entryId);
        return day(owner, date, active).entries().stream().filter(entry -> entry.id().equals(entryId)).findFirst().orElseThrow();
    }

    static void lockOwner(JdbcTemplate jdbc, UUID owner) {
        if (jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE", UUID.class, owner).isEmpty()) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
    }

    private void requireToday(LocalDate date) {
        if (!date.equals(LocalDate.ofInstant(clock.instant(), SEOUL))) throw new ApiFailure(VALIDATION_FAILED);
    }

    private UUID selection(UUID owner, LocalDate date) {
        return jdbc.queryForList("SELECT template_id FROM routine_days WHERE owner_id = ? AND routine_date = ?",
                UUID.class, owner, date).stream().findFirst().orElse(null);
    }

    private Day day(UUID owner, LocalDate date, UUID templateId) {
        var entries = templateId == null ? List.<Entry>of() : jdbc.query(SELECT_ENTRY + """
                WHERE e.owner_id = ? AND e.routine_date = ? AND e.template_id = ? ORDER BY e.position, e.id
                """, Routines::entry, owner, date, templateId);
        return new Day(date, templateId, entries);
    }

    private Template template(UUID owner, UUID id) {
        return jdbc.query("""
                SELECT t.*, d.template_id IS NOT NULL AS is_default FROM routine_templates t
                LEFT JOIN routine_defaults d ON d.owner_id = t.owner_id AND d.template_id = t.id
                WHERE t.owner_id = ? AND t.id = ?
                """, this::template, owner, id).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Template template(ResultSet row, int index) throws SQLException {
        return new Template(row.getObject("id", UUID.class), row.getString("title"), json.readValue(row.getString("items"), ITEMS),
                row.getInt("version"), row.getBoolean("is_default"));
    }

    private static Entry entry(ResultSet row, int index) throws SQLException {
        return new Entry(row.getObject("id", UUID.class), row.getObject("routine_item_id", UUID.class), row.getString("title"),
                Status.valueOf(row.getString("status")), row.getInt("position"), row.getString("quantity"),
                row.getString("progress_memo"), row.getObject("recent_date", LocalDate.class), row.getString("recent_memo"), row.getInt("version"), row.getString("starts_local_time"));
    }

    public enum Repeat { DAILY, WEEKDAYS }
    public enum Status { PENDING, DONE, SKIPPED }
    public record Item(UUID id, String title, Repeat repeat, String startsLocalTime, String quantity) {}
    public record Template(UUID id, String title, List<Item> items, int version, boolean isDefault) {}
    public record TemplateList(List<Template> items) {}
    public record Created(Template template, boolean created) {}
    public record Selection(UUID templateId) {}
    public record Day(LocalDate date, UUID templateId, List<Entry> entries) {}
    public record Entry(UUID id, UUID routineItemId, String title, Status status, int position, String quantity,
                 String progressMemo, LocalDate recentDate, String recentMemo, int version, String startsLocalTime) {}
    public record Change(int version, String title, Status status, Integer position, boolean hasQuantity, String quantity, boolean hasMemo, String memo) {}
}
