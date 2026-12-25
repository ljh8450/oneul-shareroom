package com.oneul.shareroom.today.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.oneul.shareroom.api.PreparedRead;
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
                item.startsLocalTime(), item.quantity(), item.remindAtStart())).toList();
        jdbc.update("INSERT INTO routine_templates (id, owner_id, title, items) VALUES (?, ?, ?, CAST(? AS jsonb))",
                id, owner, title, json.writeValueAsString(stored));
        return new Created(new Template(id, title, stored, 1, false), true);
    }

    @Transactional
    public Template setReminder(UUID owner, UUID templateId, UUID itemId, int version, String time, boolean enabled) {
        lockOwner(jdbc, owner);
        var template = template(owner, templateId);
        if (template.version() != version) throw new ApiFailure(VERSION_CONFLICT);
        var items = new ArrayList<>(template.items());
        var prior = items.stream().filter(i -> i.id().equals(itemId)).findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
        var updated = new Item(itemId, prior.title(), prior.repeat(), time, prior.quantity(), enabled);
        items.set(items.indexOf(prior), updated);
        jdbc.update("UPDATE routine_templates SET items = ?::jsonb, version = version + 1 WHERE owner_id = ? AND id = ?",
                json.writeValueAsString(items), owner, templateId);

        // Only an explicit change to this item's schedule replaces today's reminder.
        // Other items, completed/skipped entries and the active day selection stay intact.
        var now = clock.instant().atZone(SEOUL);
        var entries = jdbc.queryForList("""
                UPDATE routine_entries SET starts_local_time = ?::time, version = version + 1
                WHERE owner_id = ? AND routine_date = ? AND template_id = ? AND routine_item_id = ?
                  AND status = 'PENDING' RETURNING id
                """, UUID.class, time, owner, now.toLocalDate(), templateId, itemId);
        for (var id : entries) {
            if (enabled && LocalTime.parse(time).isAfter(now.toLocalTime())) {
                jdbc.update(START_REMINDER + " ON CONFLICT (owner_id,target_type,target_id) DO UPDATE SET enabled=true,lead=EXCLUDED.lead",
                        owner, id);
            } else {
                jdbc.update("DELETE FROM personal_reminders WHERE owner_id=? AND target_type='ROUTINE_ENTRY' AND target_id=?",
                        owner, id);
            }
        }
        return new Template(templateId, template.title(), items, version + 1, template.isDefault());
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

    // A single statement snapshot keeps the day's selection and both lists coherent.
    // Return each template once, even if it has many entries or no entry on this date.
    public DayWithTemplates dayWithTemplates(UUID owner, LocalDate date) {
        return dayRead(owner, date).read(jdbc);
    }

    PreparedRead<DayWithTemplates> dayRead(UUID owner, LocalDate date) {
        return new PreparedRead<>("""
                WITH choices AS (
                    SELECT t.id, t.title, t.version, t.items, d.template_id IS NOT NULL AS is_default,
                           r.template_id IS NOT NULL AS selected
                    FROM routine_templates t
                    LEFT JOIN routine_defaults d ON d.owner_id = t.owner_id AND d.template_id = t.id
                    LEFT JOIN routine_days r ON r.owner_id = t.owner_id AND r.template_id = t.id AND r.routine_date = ?
                    WHERE t.owner_id = ?
                ), daily AS (
                    %s
                    WHERE e.owner_id = ? AND e.routine_date = ? AND e.template_id = (SELECT id FROM choices WHERE selected)
                ), panel AS (
                    SELECT 0 AS section, id, title, version, items, is_default, selected,
                           NULL::uuid AS routine_item_id, NULL AS status, NULL::integer AS position,
                           NULL AS quantity, NULL AS progress_memo, NULL::date AS recent_date,
                           NULL AS recent_memo, NULL::time AS starts_local_time
                    FROM choices
                    UNION ALL
                    SELECT 1, id, title, version, NULL, NULL, NULL, routine_item_id, status, position, quantity,
                           progress_memo, recent_date, recent_memo, starts_local_time
                    FROM daily
                )
                SELECT * FROM panel ORDER BY section, position, CASE WHEN section = 0 THEN title END, id
                """.formatted(SELECT_ENTRY), rows -> {
            UUID selected = null;
            var choices = new ArrayList<Template>();
            var entries = new ArrayList<Entry>();
            while (rows.next()) {
                if (rows.getInt("section") == 0) {
                    var item = template(rows, choices.size());
                    choices.add(item);
                    if (rows.getBoolean("selected")) selected = item.id();
                } else {
                    entries.add(entry(rows, entries.size()));
                }
            }
            return new DayWithTemplates(date, selected, entries, choices);
        }, date, owner, owner, date);
    }

    private static final String START_REMINDER = """
            INSERT INTO personal_reminders(owner_id,target_type,target_id,enabled,lead)
            VALUES(?,'ROUTINE_ENTRY',?,true,interval '0 seconds')
            """;

    // The web app may never open on a given day. Prepare only opted-in defaults with an active
    // device, serializing with manual changes and never replacing an existing choice for today.
    @Transactional
    public void prepareReminderDays() {
        var now = clock.instant().atZone(SEOUL);
        LocalDate today = now.toLocalDate();
        var owners = jdbc.queryForList("""
                SELECT a.id FROM accounts a
                JOIN routine_defaults d ON d.owner_id=a.id
                JOIN routine_templates t ON (t.owner_id,t.id)=(d.owner_id,d.template_id)
                WHERE a.deleted_at IS NULL AND t.items @> '[{"remindAtStart":true}]'::jsonb
                  AND NOT EXISTS (SELECT 1 FROM routine_days day WHERE day.owner_id=a.id AND day.routine_date=?)
                  AND EXISTS (SELECT 1 FROM push_subscriptions s WHERE s.account_id=a.id AND s.revoked_at IS NULL)
                ORDER BY a.id LIMIT 32 FOR NO KEY UPDATE OF a SKIP LOCKED
                """, UUID.class, today);
        // PersonalPushJobs accepts reminders less than an hour late. A later batch or a
        // restart must not discard midnight reminders by wrapping the cutoff to yesterday.
        LocalTime earliest = now.getHour() == 0 ? LocalTime.MIDNIGHT : now.toLocalTime().minusHours(1).plusNanos(1);
        for (UUID owner : owners) {
            if (selection(owner, today) != null) continue;
            var defaults = jdbc.queryForList("""
                    SELECT t.id FROM routine_defaults d JOIN routine_templates t ON d.template_id=t.id
                    WHERE d.owner_id=? AND t.items @> '[{"remindAtStart":true}]'::jsonb
                    """, UUID.class, owner);
            if (!defaults.isEmpty()) prepareDay(owner, today, defaults.getFirst(), earliest);
        }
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
        prepareDay(owner, date, chosen, clock.instant().atZone(SEOUL).toLocalTime());
        return day(owner, date, chosen);
    }

    private void prepareDay(UUID owner, LocalDate date, UUID chosen, LocalTime earliest) {
        var template = template(owner, chosen);
        int created = jdbc.update("""
                INSERT INTO routine_snapshots (owner_id, routine_date, template_id) VALUES (?, ?, ?)
                ON CONFLICT DO NOTHING
                """, owner, date, chosen);
        if (created == 1) {
            var weekday = date.getDayOfWeek().getValue() <= DayOfWeek.FRIDAY.getValue();
            int position = 0;
            var entries = new ArrayList<Object[]>();
            var reminders = new ArrayList<Object[]>();
            for (var item : template.items()) {
                if (item.repeat() == Repeat.DAILY || weekday) {
                    UUID id = UUID.randomUUID();
                    entries.add(new Object[] { id, owner, date, chosen, item.id(), item.title(), position++,
                            item.quantity(), item.startsLocalTime() });
                    if (Boolean.TRUE.equals(item.remindAtStart()) && !LocalTime.parse(item.startsLocalTime()).isBefore(earliest)) {
                        reminders.add(new Object[] { owner, id });
                    }
                }
            }
            if (!entries.isEmpty()) jdbc.batchUpdate("""
                    INSERT INTO routine_entries (id, owner_id, routine_date, template_id, routine_item_id, title, position, quantity, starts_local_time)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::time)
                    """, entries);
            if (!reminders.isEmpty()) jdbc.batchUpdate(START_REMINDER, reminders);
        }
        jdbc.update("""
                INSERT INTO routine_days (owner_id, routine_date, template_id) VALUES (?, ?, ?)
                ON CONFLICT (owner_id, routine_date) DO UPDATE SET template_id = EXCLUDED.template_id
                """, owner, date, chosen);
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
    public record Item(UUID id, String title, Repeat repeat, String startsLocalTime, String quantity,
                       @JsonInclude(JsonInclude.Include.NON_NULL) Boolean remindAtStart) {
        public Item(UUID id, String title, Repeat repeat, String startsLocalTime, String quantity) {
            this(id, title, repeat, startsLocalTime, quantity, null);
        }
    }
    public record Template(UUID id, String title, List<Item> items, int version, boolean isDefault) {}
    public record TemplateList(List<Template> items) {}
    public record Created(Template template, boolean created) {}
    public record Selection(UUID templateId) {}
    public record Day(LocalDate date, UUID templateId, List<Entry> entries) {}
    public record DayWithTemplates(LocalDate date, UUID templateId, List<Entry> entries, List<Template> templates) {}
    public record Entry(UUID id, UUID routineItemId, String title, Status status, int position, String quantity,
                 String progressMemo, LocalDate recentDate, String recentMemo, int version, String startsLocalTime) {}
    public record Change(int version, String title, Status status, Integer position, boolean hasQuantity, String quantity, boolean hasMemo, String memo) {}
}
