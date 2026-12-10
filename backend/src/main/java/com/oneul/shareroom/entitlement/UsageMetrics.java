package com.oneul.shareroom.entitlement;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
public class UsageMetrics {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final TeamEntitlements entitlements;
    private final Clock clock;

    UsageMetrics(JdbcTemplate jdbc, TeamService teams, TeamEntitlements entitlements, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.entitlements = entitlements;
        this.clock = clock;
    }

    @Transactional
    public void record(UUID actor, Event request) {
        if (request.teamId() == null) {
            // A Today navigation counts once in each joined team that enabled pilot metrics.
            jdbc.update("""
                    INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                    SELECT m.team_id, 'TODAY_OPENED', ?, ? FROM memberships m
                    JOIN effective_team_entitlements e ON e.team_id = m.team_id AND e.metrics_enabled
                    WHERE m.account_id = ? AND m.revoked_at IS NULL ON CONFLICT DO NOTHING
                    """, request.eventId(), today(), actor);
            return;
        }
        teams.lockForMember(request.teamId(), actor);
        if (request.meetingId() != null) entitlements.requireMeeting(request.teamId(), request.meetingId());
        insert(request.teamId(), request.kind().name(), request.eventId());
    }

    public void finalized(UUID teamId, UUID meetingId) {
        insert(teamId, "MEETING_FINALIZED", meetingId);
    }

    public void captured(UUID teamId, UUID taskId) {
        insert(teamId, "PREPARATION_CAPTURED", taskId);
    }

    public void materialsReused(UUID teamId, UUID destinationMeetingId, List<UUID> materialIds) {
        if (materialIds.isEmpty()) return;
        var date = today();
        var rows = materialIds.stream().map(id -> {
            var eventId = UUID.nameUUIDFromBytes((destinationMeetingId + "/" + id).getBytes(StandardCharsets.UTF_8));
            return new Object[] { eventId, date, teamId };
        }).toList();
        jdbc.batchUpdate("""
                INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                SELECT team_id, 'MATERIAL_REUSED', ?, ? FROM effective_team_entitlements WHERE team_id = ? AND metrics_enabled
                ON CONFLICT DO NOTHING
                """, rows);
    }

    private void insert(UUID teamId, String kind, UUID eventId) {
        jdbc.update("""
                INSERT INTO team_usage_events (team_id, kind, event_id, event_date)
                SELECT team_id, ?, ?, ? FROM effective_team_entitlements WHERE team_id = ? AND metrics_enabled
                ON CONFLICT DO NOTHING
                """, kind, eventId, today(), teamId);
    }

    public Report report(UUID operatorId, UUID teamId, LocalDate from, LocalDate to) {
        return new Report(jdbc.query("""
                SELECT e.kind, e.event_date, count(*) AS count FROM team_usage_events e
                JOIN operator_roles r ON r.team_id = e.team_id AND r.account_id = ? AND r.revoked_at IS NULL
                WHERE (?::uuid IS NULL OR e.team_id = ?) AND e.event_date BETWEEN ? AND ?
                GROUP BY e.kind, e.event_date ORDER BY e.event_date DESC, e.kind
                """, (row, index) -> new Count(row.getString("kind"), row.getObject("event_date", LocalDate.class), row.getLong("count")),
                operatorId, teamId, teamId, from, to));
    }

    public LocalDate today() { return LocalDate.ofInstant(clock.instant(), SEOUL); }

    public static Event parse(JsonNode body) {
        requireObjectSize(body, 4);
        var result = new Event(parseUuid(stringValue(body.path("eventId"))),
                enumValue(ClientKind.class, stringValue(body.path("kind"))), nullableId(body.path("teamId")),
                nullableId(body.path("meetingId")));
        if (result.kind() == ClientKind.TODAY_OPENED ? result.meetingId() != null
                : result.teamId() == null || (result.kind() == ClientKind.PREPARATION_STARTED && result.meetingId() == null)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return result;
    }

    private static UUID nullableId(JsonNode node) { return node.isNull() ? null : parseUuid(stringValue(node)); }

    public enum ClientKind { TODAY_OPENED, SOURCE_OPENED, PREPARATION_STARTED }
    public record Event(UUID eventId, ClientKind kind, UUID teamId, UUID meetingId) {}
    public record Count(String metric, LocalDate date, long count) {}
    public record Report(List<Count> items) {}
}
