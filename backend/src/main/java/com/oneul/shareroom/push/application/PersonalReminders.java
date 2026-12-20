package com.oneul.shareroom.push.application;

import java.sql.*;
import java.time.*;
import java.util.*;

import com.oneul.shareroom.api.ApiFailure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
public class PersonalReminders {
    public enum Kind {
        TASK,
        PERSONAL_EVENT,
        ROUTINE_ENTRY
    }

    public record Reminder(
            UUID id,
            String title,
            String targetType,
            UUID targetId,
            Instant remindAt,
            boolean enabled,
            String status) {}

    public record Target(
            String title, Instant anchor, String targetType, UUID targetId, Reminder reminder) {}

    private static final String TARGET =
            """
            SELECT t.*,r.id,r.enabled,t.anchor-r.lead AS remind_at, EXISTS (
                SELECT 1 FROM personal_reminder_deliveries d WHERE d.reminder_id=r.id
                AND d.due_at=t.anchor-r.lead AND d.outcome='ACCEPTED') AS delivered
            FROM personal_reminder_targets t LEFT JOIN personal_reminders r USING(owner_id,target_type,target_id)
            """;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MeetingReminders locks;

    PersonalReminders(JdbcTemplate jdbc, Clock clock, MeetingReminders locks) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.locks = locks;
    }

    public List<Reminder> list(UUID owner) {
        var now = Timestamp.from(clock.instant());
        return jdbc.query(
                TARGET
                        + """
                        WHERE t.owner_id=? AND r.id IS NOT NULL
                        ORDER BY CASE WHEN r.enabled AND t.anchor-r.lead>=? THEN t.anchor-r.lead END ASC NULLS LAST,
                                 r.enabled DESC, remind_at DESC, r.id LIMIT 100
                        """,
                (rs, n) -> reminder(rs),
                owner, now);
    }

    public Target target(UUID owner, Kind kind, UUID id) {
        return one(
                TARGET + " WHERE t.owner_id=? AND t.target_type=? AND t.target_id=?",
                owner,
                kind.name(),
                id);
    }

    public Target open(UUID owner, UUID reminder) {
        return one(TARGET + " WHERE t.owner_id=? AND r.id=? AND r.enabled", owner, reminder);
    }

    private Target one(String query, Object... args) {
        return jdbc
                .query(
                        query,
                        (r, n) ->
                                new Target(
                                        r.getString("title"),
                                        r.getTimestamp("anchor").toInstant(),
                                        r.getString("target_type"),
                                        r.getObject("target_id", UUID.class),
                                        reminder(r)),
                        args)
                .stream()
                .findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Reminder reminder(ResultSet r) throws SQLException {
        UUID id = r.getObject("id", UUID.class);
        if (id == null) return null;
        boolean enabled = r.getBoolean("enabled");
        Instant due = r.getTimestamp("remind_at").toInstant();
        String status =
                !enabled
                        ? "DISABLED"
                        : r.getBoolean("delivered")
                                ? "DELIVERED"
                                : due.plusSeconds(3600).isAfter(clock.instant())
                                        ? "PENDING"
                                        : "EXPIRED";
        return new Reminder(
                id,
                r.getString("title"),
                r.getString("target_type"),
                r.getObject("target_id", UUID.class),
                enabled ? due : null,
                enabled,
                status);
    }

    @Transactional
    public Reminder set(UUID owner, Kind kind, UUID id, boolean enabled, Instant at) {
        locks.lockAccount(owner);
        Target target = target(owner, kind, id);
        if (enabled && (at == null || !at.isAfter(clock.instant())))
            throw new ApiFailure(VALIDATION_FAILED);
        jdbc.update(
                """
                INSERT INTO personal_reminders(owner_id,target_type,target_id,enabled,lead) VALUES(?,?,?,?,?::timestamptz-?::timestamptz)
                ON CONFLICT(owner_id,target_type,target_id) DO UPDATE SET enabled=EXCLUDED.enabled,lead=EXCLUDED.lead
                """,
                owner,
                kind.name(),
                id,
                enabled,
                Timestamp.from(target.anchor()),
                Timestamp.from(enabled ? at : target.anchor()));
        return target(owner, kind, id).reminder();
    }
}
