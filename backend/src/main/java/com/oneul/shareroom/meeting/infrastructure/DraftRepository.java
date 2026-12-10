package com.oneul.shareroom.meeting.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Content;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Create;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Kind;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Purpose;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.SourceSelection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class DraftRepository {
    private static final String SELECT_VISIBLE = """
            SELECT d.id, d.team_id, d.author_membership_id, d.kind, d.meeting_purpose,
                   selected.version, selected.title, selected.template_version_id, selected.content, selected.shared_at IS NOT NULL AS shared,
                   (SELECT max(s.version) FROM meeting_document_versions s WHERE s.draft_id = d.id AND s.shared_at IS NOT NULL)
                       AS shared_version
            FROM meeting_document_drafts d JOIN LATERAL (
                SELECT v.version, v.title, v.template_version_id, v.content, v.shared_at
                FROM meeting_document_versions v WHERE v.draft_id = d.id
                   AND (v.shared_at IS NOT NULL OR (NOT ? AND d.author_membership_id = ?))
                ORDER BY v.version DESC LIMIT 1
            ) selected ON true WHERE d.team_id = ? AND d.meeting_id = ?
            """;
    private static final String SELECT_VERSION = """
            SELECT d.id, d.team_id, d.author_membership_id, d.kind, d.meeting_purpose,
                   v.version, v.title, v.template_version_id, v.content, v.shared_at IS NOT NULL AS shared,
                   (SELECT max(s.version) FROM meeting_document_versions s WHERE s.draft_id = d.id AND s.shared_at IS NOT NULL)
                       AS shared_version
            FROM meeting_document_drafts d JOIN meeting_document_versions v ON v.draft_id = d.id
            WHERE d.team_id = ? AND d.meeting_id = ? AND d.id = ? AND d.author_membership_id = ? AND v.version = ?
            """;

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    DraftRepository(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public List<Stored> list(UUID teamId, UUID meetingId, UUID member, UUID after, int limit) {
        return jdbc.query(SELECT_VISIBLE + """
                AND (CAST(? AS uuid) IS NULL OR d.id > ?) ORDER BY d.id LIMIT ?
                """, this::stored, false, member, teamId, meetingId, after, after, limit + 1);
    }

    public void insertDraft(UUID teamId, UUID meetingId, UUID member, UUID id, Create request) {
        jdbc.update("""
                INSERT INTO meeting_document_drafts (id, team_id, meeting_id, author_membership_id, kind, meeting_purpose)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, teamId, meetingId, member, request.kind().name(), request.purpose().name());
    }

    public void share(UUID teamId, UUID id, int expectedVersion, Instant now) {
        jdbc.update("""
                UPDATE meeting_document_versions SET shared_at = ?
                WHERE team_id = ? AND draft_id = ? AND version = ?
                """, Timestamp.from(now), teamId, id, expectedVersion);
    }

    public void insertVersion(UUID teamId, UUID id, int version, String title, SourceSelection selection, Content content) {
        jdbc.update("""
                INSERT INTO meeting_document_versions (team_id, draft_id, version, title, template_version_id, content)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, teamId, id, version, title, selection.templateVersionId(), json.writeValueAsString(content));
    }

    public Stored find(UUID teamId, UUID meetingId, UUID id, UUID member, boolean sharedOnly) {
        return jdbc.query(SELECT_VISIBLE + "AND d.id = ?", this::stored,
                sharedOnly, member, teamId, meetingId, id).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public Stored version(UUID teamId, UUID meetingId, UUID id, UUID member, int version) {
        return jdbc.query(SELECT_VERSION, this::stored, teamId, meetingId, id, member, version)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Stored stored(ResultSet row, int index) throws SQLException {
        return new Stored(row.getObject("id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("author_membership_id", UUID.class), Kind.valueOf(row.getString("kind")),
                Purpose.valueOf(row.getString("meeting_purpose")), row.getInt("version"), row.getString("title"),
                row.getObject("template_version_id", UUID.class), json.readValue(row.getString("content"), Content.class),
                row.getBoolean("shared"), row.getObject("shared_version", Integer.class));
    }

    public record Stored(UUID id, UUID teamId, UUID authorMembershipId, Kind kind, Purpose purpose, int version,
            String title, UUID templateVersionId, Content content, boolean shared, Integer sharedVersion) {}
}
