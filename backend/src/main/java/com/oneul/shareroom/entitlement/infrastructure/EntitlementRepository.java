package com.oneul.shareroom.entitlement.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import com.oneul.shareroom.entitlement.domain.TeamEntitlement.*;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class EntitlementRepository {
    private static final String HISTORY = """
            SELECT e.*, a.display_name, actor.id AS actor_membership_id FROM visible_team_audit_events e
            LEFT JOIN accounts a ON a.id = e.actor_id
            LEFT JOIN memberships actor ON actor.team_id = e.team_id AND actor.account_id = e.actor_id
            WHERE e.team_id = ?
            """;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final Clock clock;

    EntitlementRepository(JdbcTemplate jdbc, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.json = json;
        this.clock = clock;
    }

    public View current(UUID teamId) {
        return jdbc.query("SELECT * FROM effective_team_entitlements WHERE team_id = ?", this::view, teamId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public Settings configured(UUID teamId) {
        return jdbc.query("SELECT * FROM team_entitlements WHERE team_id = ?", this::settings, teamId)
                .stream().findFirst().orElse(new Settings(Plan.PILOT, null, null, true, true, true, false));
    }

    public void lockTeam(UUID teamId) {
        jdbc.queryForObject("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, teamId);
    }

    public void saveChange(UUID teamId, UUID actor, String billingEventId, Settings previous, Settings request) {
        jdbc.update("""
                INSERT INTO team_entitlements (team_id, plan, valid_until, history_depth, search_enabled,
                    version_history_enabled, audit_history_enabled, metrics_enabled)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (team_id) DO UPDATE SET plan = EXCLUDED.plan, valid_until = EXCLUDED.valid_until,
                    history_depth = EXCLUDED.history_depth, search_enabled = EXCLUDED.search_enabled,
                    version_history_enabled = EXCLUDED.version_history_enabled, audit_history_enabled = EXCLUDED.audit_history_enabled,
                    metrics_enabled = EXCLUDED.metrics_enabled
                """, teamId, request.plan().name(), request.validUntil() == null ? null : Timestamp.from(request.validUntil()),
                request.historyDepth(), request.searchEnabled(), request.versionHistoryEnabled(), request.auditHistoryEnabled(),
                request.metricsEnabled());
        jdbc.update("""
                INSERT INTO team_entitlement_changes (id, team_id, actor_id, billing_event_id, before_state, after_state, changed_at)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb), CAST(? AS jsonb), ?)
                """, UUID.randomUUID(), teamId, actor, billingEventId, json.writeValueAsString(previous), json.writeValueAsString(request),
                Timestamp.from(clock.instant()));
    }

    public void requireMeeting(UUID teamId, UUID meetingId) {
        if (jdbc.queryForList("SELECT id FROM visible_team_meetings WHERE team_id = ? AND id = ?", UUID.class,
                teamId, meetingId).isEmpty()) throw new ApiFailure(NOT_FOUND);
    }

    public List<Change> history(UUID teamId, Timestamp before, UUID beforeId, int limit) {
        return jdbc.query(HISTORY + " AND (e.occurred_at, e.id) < (?, ?) ORDER BY e.occurred_at DESC, e.id DESC LIMIT ?",
                this::change, teamId, before, beforeId, limit);
    }

    public Change auditItem(UUID teamId, UUID id) {
        return jdbc.query(HISTORY + " AND e.id = ?", this::change, teamId, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Change change(ResultSet row, int index) throws SQLException {
        String before = row.getString("before_state");
        String after = row.getString("after_state");
        return new Change(row.getObject("id", UUID.class), row.getString("kind"), row.getString("display_name"),
                row.getTimestamp("occurred_at").toInstant(), row.getObject("actor_membership_id", UUID.class),
                row.getObject("meeting_id", UUID.class), before == null ? null : json.readValue(before, Settings.class),
                after == null ? null : json.readValue(after, Settings.class), row.getString("previous_name"), row.getString("new_name"));
    }

    private View view(ResultSet row, int index) throws SQLException {
        var setting = settings(row, index);
        return new View(row.getObject("team_id", UUID.class), setting.plan(), Plan.valueOf(row.getString("configured_plan")),
                setting.validUntil(), row.getBoolean("expired"), setting.historyDepth(), setting.searchEnabled(),
                setting.versionHistoryEnabled(), setting.auditHistoryEnabled(), setting.metricsEnabled());
    }

    private Settings settings(ResultSet row, int index) throws SQLException {
        Timestamp expires = row.getTimestamp("valid_until");
        return new Settings(Plan.valueOf(row.getString("plan")), expires == null ? null : expires.toInstant(),
                row.getObject("history_depth", Integer.class), row.getBoolean("search_enabled"),
                row.getBoolean("version_history_enabled"), row.getBoolean("audit_history_enabled"), row.getBoolean("metrics_enabled"));
    }

    public record TeamOption(UUID teamId, String name) {}

    public List<TeamOption> operatorTeams(UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name FROM operator_roles r JOIN teams t ON t.id = r.team_id
                WHERE r.account_id = ? AND r.revoked_at IS NULL ORDER BY t.name, t.id
                """, (row, index) -> new TeamOption(row.getObject("id", UUID.class), row.getString("name")), actor);
    }
}
