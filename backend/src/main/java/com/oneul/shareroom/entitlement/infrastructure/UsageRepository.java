package com.oneul.shareroom.entitlement.infrastructure;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class UsageRepository {
    private final JdbcTemplate jdbc;

    UsageRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void recordToday(UUID actor, UUID eventId, LocalDate date) {
        jdbc.update("""
                INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                SELECT m.team_id, 'TODAY_OPENED', ?, ? FROM memberships m
                JOIN effective_team_entitlements e ON e.team_id = m.team_id AND e.metrics_enabled
                WHERE m.account_id = ? AND m.revoked_at IS NULL ON CONFLICT DO NOTHING
                """, eventId, date, actor);
    }

    public void recordReused(List<Object[]> rows) {
        jdbc.batchUpdate("""
                INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                SELECT team_id, 'MATERIAL_REUSED', ?, ? FROM effective_team_entitlements WHERE team_id = ? AND metrics_enabled
                ON CONFLICT DO NOTHING
                """, rows);
    }

    public void insert(UUID teamId, String kind, UUID eventId, LocalDate date) {
        jdbc.update("""
                INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                SELECT team_id, ?, ?, ? FROM effective_team_entitlements WHERE team_id = ? AND metrics_enabled
                ON CONFLICT DO NOTHING
                """, kind, eventId, date, teamId);
    }

    public List<Count> counts(UUID operatorId, UUID teamId, LocalDate from, LocalDate to) {
        return jdbc.query("""
                SELECT e.kind, e.event_date, count(*) AS count FROM team_usage_events e
                JOIN operator_roles r ON r.team_id = e.team_id AND r.account_id = ? AND r.revoked_at IS NULL
                WHERE (?::uuid IS NULL OR e.team_id = ?) AND e.event_date BETWEEN ? AND ?
                GROUP BY e.kind, e.event_date ORDER BY e.event_date DESC, e.kind
                """, (row, index) -> new Count(row.getString("kind"), row.getObject("event_date", LocalDate.class), row.getLong("count")),
                operatorId, teamId, teamId, from, to);
    }

    public record Count(String metric, LocalDate date, long count) {}
}
