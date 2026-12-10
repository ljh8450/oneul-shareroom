package com.oneul.shareroom.meeting.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class TeamTemplates {
    static final String LATEST = """
            FROM team_templates t JOIN LATERAL (
                SELECT id, number, title, body FROM template_versions
                WHERE team_id = t.team_id AND template_id = t.id ORDER BY number DESC LIMIT 1
            ) v ON true
            """;
    private static final String DOCUMENT = """
            SELECT t.id, t.kind, t.archived_at IS NOT NULL AS archived, v.id AS latest_version_id, v.number, v.title
            """ + LATEST;

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    TeamTemplates(JdbcTemplate jdbc, TeamService teams, MeetingService meetings,
            WriteRequests writes, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Document> list(UUID teamId, UUID actor, UUID after, int limit) {
        teams.requireMember(teamId, actor);
        var rows = jdbc.query(DOCUMENT + """
                WHERE t.team_id = ? AND t.archived_at IS NULL AND (CAST(? AS uuid) IS NULL OR t.id > ?)
                ORDER BY t.id LIMIT ?
                """, TeamTemplates::document, teamId, after, after, limit + 1);
        return CatalogPage.of(rows, limit, item -> item.id().toString());
    }

    @Transactional
    public Written<Document> create(UUID teamId, UUID actor, UUID key, Create request) {
        teams.lockForLeader(teamId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "createTeamTemplate", key, teamId + "\n" + json.writeValueAsString(request), id);
        if (previous.isPresent()) {
            var template = requireDocument(teamId, previous.get());
            var first = jdbc.queryForObject("""
                    SELECT id, number, title, body, created_at FROM template_versions
                    WHERE team_id = ? AND template_id = ? AND number = 1
                    """, TeamTemplates::version, teamId, template.id());
            return new Written<>(new Document(template.id(), first.title(), template.kind(), 1, false, first.id()), false);
        }
        jdbc.update("INSERT INTO team_templates (id, team_id, kind) VALUES (?, ?, ?)", id, teamId, request.kind().name());
        UUID versionId = UUID.randomUUID();
        insertVersion(teamId, id, versionId, 1, request.title(), request.body());
        return new Written<>(new Document(id, request.title(), request.kind(), 1, false, versionId), true);
    }

    @Transactional
    public Written<Version> revise(UUID teamId, UUID id, UUID actor, UUID key, Revise request) {
        teams.lockForLeader(teamId, actor);
        var current = requireDocument(teamId, id);
        UUID versionId = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "saveTeamTemplateVersion", key,
                teamId + "/" + id + "\n" + json.writeValueAsString(request), versionId);
        if (previous.isPresent()) return new Written<>(requireVersion(teamId, previous.get()), false);
        if (current.archived() || current.version() != request.expectedVersion()) throw new ApiFailure(VERSION_CONFLICT);
        insertVersion(teamId, id, versionId, current.version() + 1, request.title(), request.body());
        return new Written<>(requireVersion(teamId, versionId), true);
    }

    @Transactional
    public void archive(UUID teamId, UUID id, UUID actor, int expectedVersion) {
        teams.lockForLeader(teamId, actor);
        var current = requireDocument(teamId, id);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        jdbc.update("UPDATE team_templates SET archived_at = ? WHERE team_id = ? AND id = ? AND archived_at IS NULL",
                Timestamp.from(clock.instant()), teamId, id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Version> versions(UUID teamId, UUID id, UUID actor, Integer before, int limit) {
        teams.requireMember(teamId, actor);
        requireDocument(teamId, id);
        var rows = jdbc.query("""
                SELECT id, number, title, body, created_at FROM visible_template_versions
                WHERE team_id = ? AND template_id = ? AND (CAST(? AS int) IS NULL OR number < ?)
                ORDER BY number DESC LIMIT ?
                """, TeamTemplates::version, teamId, id, before, before, limit + 1);
        return CatalogPage.of(rows, limit, item -> Integer.toString(item.number()));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Version original(UUID teamId, UUID id, UUID versionId, UUID actor) {
        teams.requireMember(teamId, actor);
        return jdbc.query("""
                SELECT id, number, title, body, created_at FROM visible_template_versions
                WHERE team_id = ? AND template_id = ? AND id = ?
                """, TeamTemplates::version, teamId, id, versionId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    Selection findSelection(UUID teamId, UUID versionId) {
        return jdbc.query("""
                SELECT t.id AS template_id, t.kind, v.id, v.number, v.title, v.body, v.created_at
                FROM visible_template_versions v JOIN team_templates t ON t.team_id = v.team_id AND t.id = v.template_id
                WHERE v.team_id = ? AND v.id = ?
                """, (row, index) -> new Selection(row.getObject("template_id", UUID.class),
                Kind.valueOf(row.getString("kind")), version(row, index)), teamId, versionId)
                .stream().findFirst().orElse(null);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Selection> selections(UUID teamId, UUID meetingId, UUID actor, UUID after, int limit) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query("""
                SELECT t.id AS template_id, t.kind, v.id, v.number, v.title, v.body, v.created_at
                FROM meeting_template_versions chosen
                JOIN visible_template_versions v ON v.team_id = chosen.team_id AND v.id = chosen.template_version_id
                JOIN team_templates t ON t.team_id = v.team_id AND t.id = v.template_id
                WHERE chosen.team_id = ? AND chosen.meeting_id = ? AND (CAST(? AS uuid) IS NULL OR v.id > ?)
                ORDER BY v.id LIMIT ?
                """, (row, index) -> new Selection(row.getObject("template_id", UUID.class),
                Kind.valueOf(row.getString("kind")), version(row, index)), teamId, meetingId, after, after, limit + 1);
        return CatalogPage.of(rows, limit, item -> item.version().id().toString());
    }

    @Transactional
    public void select(UUID teamId, UUID meetingId, UUID versionId, UUID actor) {
        teams.lockForLeader(teamId, actor);
        if (meetings.findMeeting(teamId, meetingId).status() == Meeting.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        if (jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM meeting_template_versions linked
                    JOIN visible_template_versions v ON v.team_id = linked.team_id AND v.id = linked.template_version_id
                    WHERE linked.team_id = ? AND linked.meeting_id = ? AND linked.template_version_id = ?)
                """, Boolean.class, teamId, meetingId, versionId)) return;
        var updated = jdbc.update("""
                INSERT INTO meeting_template_versions (team_id, meeting_id, template_version_id)
                SELECT v.team_id, ?, v.id FROM visible_template_versions v
                JOIN team_templates t ON t.team_id = v.team_id AND t.id = v.template_id
                WHERE v.team_id = ? AND v.id = ? AND t.archived_at IS NULL
                """, meetingId, teamId, versionId);
        if (updated == 0) throw new ApiFailure(NOT_FOUND);
    }

    private void insertVersion(UUID teamId, UUID id, UUID versionId, int number, String title, String body) {
        jdbc.update("""
                INSERT INTO template_versions (id, team_id, template_id, number, title, body, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, versionId, teamId, id, number, title, body, Timestamp.from(clock.instant()));
    }

    private Document requireDocument(UUID teamId, UUID id) {
        return jdbc.query(DOCUMENT + "WHERE t.team_id = ? AND t.id = ?", TeamTemplates::document, teamId, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Version requireVersion(UUID teamId, UUID id) {
        return jdbc.query("""
                SELECT id, number, title, body, created_at FROM template_versions WHERE team_id = ? AND id = ?
                """, TeamTemplates::version, teamId, id).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Document document(ResultSet row, int index) throws SQLException {
        return new Document(row.getObject("id", UUID.class), row.getString("title"), Kind.valueOf(row.getString("kind")),
                row.getInt("number"), row.getBoolean("archived"), row.getObject("latest_version_id", UUID.class));
    }

    private static Version version(ResultSet row, int index) throws SQLException {
        return new Version(row.getObject("id", UUID.class), row.getInt("number"), row.getString("title"),
                row.getString("body"), row.getTimestamp("created_at").toInstant());
    }

    public enum Kind { STUDY_AGENDA, PROJECT_AGENDA, MINUTES, PRESENTATION, REFLECTION }
    public record Create(String title, Kind kind, String body) {}
    public record Revise(String title, String body, int expectedVersion) {}
    public record Document(UUID id, String title, Kind kind, int version, boolean archived, UUID latestVersionId) {}
    public record Version(UUID id, int number, String title, String body, Instant createdAt) {}
    public record Selection(UUID templateId, Kind kind, Version version) {}
    public record Written<T>(T value, boolean created) {}
}
