package com.oneul.shareroom.meeting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Block;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Content;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Create;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Interview;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Kind;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Purpose;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Role;
import com.oneul.shareroom.meeting.MeetingDraftWrite.SourceSelection;
import com.oneul.shareroom.meeting.MeetingDraftWrite.Update;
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
class MeetingDrafts {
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
    private final TeamService teams;
    private final MeetingService meetings;
    private final MeetingDraftSources sources;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeetingEvents events;

    MeetingDrafts(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, MeetingDraftSources sources,
            WriteRequests writes, ObjectMapper json, Clock clock, MeetingEvents events) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.sources = sources;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
        this.events = events;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<View> list(UUID teamId, UUID meetingId, UUID actor, UUID after, int limit) {
        UUID member = teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query(SELECT_VISIBLE + """
                AND (CAST(? AS uuid) IS NULL OR d.id > ?) ORDER BY d.id LIMIT ?
                """, this::stored, false, member, teamId, meetingId, after, after, limit + 1);
        return CatalogPage.of(rows, limit, row -> row.id().toString())
                .map(row -> view(row, member.equals(row.authorMembershipId())));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(UUID teamId, UUID meetingId, UUID id, UUID actor, boolean sharedOnly) {
        UUID member = teams.requireMember(teamId, actor);
        var row = find(teamId, meetingId, id, member, sharedOnly);
        return view(row, !sharedOnly && member.equals(row.authorMembershipId()));
    }

    @Transactional
    public Created create(UUID teamId, UUID meetingId, UUID actor, UUID key, Create request) {
        UUID member = teams.lockForMember(teamId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "createMeetingDraft", key,
                teamId + "/" + meetingId + "\n" + json.writeValueAsString(request), id);
        if (previous.isPresent()) return new Created(view(version(teamId, meetingId, previous.get(), member, 1), true), false);
        requireWriteableMeeting(teamId, meetingId);
        var template = sources.validate(teamId, request.sources());
        jdbc.update("""
                INSERT INTO meeting_document_drafts (id, team_id, meeting_id, author_membership_id, kind, meeting_purpose)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, teamId, meetingId, member, request.kind().name(), request.purpose().name());
        insertVersion(teamId, id, 1, request.title(), request.sources(),
                MeetingDraftExamples.build(request.purpose(), request.title(), request.interview(), templateBody(template)));
        return new Created(view(version(teamId, meetingId, id, member, 1), true), true);
    }

    @Transactional
    public View update(UUID teamId, UUID meetingId, UUID id, UUID actor, Update request) {
        UUID member = teams.lockForMember(teamId, actor);
        requireWriteableMeeting(teamId, meetingId);
        var current = authorDraft(teamId, meetingId, id, member);
        if (current.version() != request.expectedVersion()) throw new ApiFailure(VERSION_CONFLICT);
        MeetingDraftWrite.validateInterview(current.kind(), request.content().interview());
        var previous = sources.selection(teamId, id, current.version(), current.templateVersionId());
        var selection = request.sources() == null ? previous : request.sources();
        // Keep textual edits possible when a previously chosen source gets withdrawn.
        if (request.sources() != null) sources.validate(teamId, selection);
        if (current.title().equals(request.title()) && current.content().equals(request.content()) && selection.equals(previous)) {
            return view(current, true);
        }
        int next = current.version() + 1;
        insertVersion(teamId, id, next, request.title(), selection, request.content());
        return view(version(teamId, meetingId, id, member, next), true);
    }

    @Transactional
    public View build(UUID teamId, UUID meetingId, UUID id, UUID actor, UUID key, int expectedVersion) {
        UUID member = teams.lockForMember(teamId, actor);
        var current = authorDraft(teamId, meetingId, id, member);
        var previous = writes.claimSingle(actor, "buildMeetingDraft", key,
                teamId + "/" + meetingId + "/" + id + "/" + expectedVersion, id);
        if (previous.isPresent()) return view(version(teamId, meetingId, id, member, expectedVersion + 1), true);
        requireWriteableMeeting(teamId, meetingId);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        var selection = sources.selection(teamId, id, expectedVersion, current.templateVersionId());
        var template = sources.validate(teamId, selection);
        int next = expectedVersion + 1;
        insertVersion(teamId, id, next, current.title(), selection, MeetingDraftExamples.build(
                current.purpose(), current.title(), current.content().interview(), templateBody(template)));
        return view(version(teamId, meetingId, id, member, next), true);
    }

    @Transactional
    public View share(UUID teamId, UUID meetingId, UUID id, UUID actor, int expectedVersion) {
        UUID member = teams.lockForMember(teamId, actor);
        var current = authorDraft(teamId, meetingId, id, member);
        if (current.sharedVersion() != null && current.sharedVersion() == expectedVersion) {
            return view(version(teamId, meetingId, id, member, expectedVersion), false);
        }
        requireWriteableMeeting(teamId, meetingId);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        sources.validate(teamId, sources.selection(teamId, id, expectedVersion, current.templateVersionId()));
        jdbc.update("""
                UPDATE meeting_document_versions SET shared_at = ?
                WHERE team_id = ? AND draft_id = ? AND version = ?
                """, Timestamp.from(clock.instant()), teamId, id, expectedVersion);
        if (current.kind() == Kind.PRESENTATION) events.record(teamId, meetingId, MeetingEvents.Kind.DRAFT, id);
        return view(version(teamId, meetingId, id, member, expectedVersion), false);
    }

    private void insertVersion(UUID teamId, UUID id, int version, String title, SourceSelection selection, Content content) {
        jdbc.update("""
                INSERT INTO meeting_document_versions (team_id, draft_id, version, title, template_version_id, content)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb))
                """, teamId, id, version, title, selection.templateVersionId(), json.writeValueAsString(content));
        sources.insert(teamId, id, version, selection);
    }

    private Stored authorDraft(UUID teamId, UUID meetingId, UUID id, UUID member) {
        var row = find(teamId, meetingId, id, member, false);
        if (!row.authorMembershipId().equals(member)) throw new ApiFailure(NOT_FOUND);
        return row;
    }

    private Stored find(UUID teamId, UUID meetingId, UUID id, UUID member, boolean sharedOnly) {
        return jdbc.query(SELECT_VISIBLE + "AND d.id = ?", this::stored,
                sharedOnly, member, teamId, meetingId, id).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Stored version(UUID teamId, UUID meetingId, UUID id, UUID member, int version) {
        return jdbc.query(SELECT_VERSION, this::stored, teamId, meetingId, id, member, version)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private void requireWriteableMeeting(UUID teamId, UUID meetingId) {
        if (meetings.findMeeting(teamId, meetingId).status() == MeetingService.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
    }

    private Stored stored(ResultSet row, int index) throws SQLException {
        return new Stored(row.getObject("id", UUID.class), row.getObject("team_id", UUID.class),
                row.getObject("author_membership_id", UUID.class), Kind.valueOf(row.getString("kind")),
                Purpose.valueOf(row.getString("meeting_purpose")), row.getInt("version"), row.getString("title"),
                row.getObject("template_version_id", UUID.class), json.readValue(row.getString("content"), Content.class),
                row.getBoolean("shared"), row.getObject("shared_version", Integer.class));
    }

    private View view(Stored row, boolean author) {
        var selection = sources.selection(row.teamId(), row.id(), row.version(), row.templateVersionId());
        var visible = sources.visible(row.teamId(), selection);
        var template = sources.template(row.teamId(), row.templateVersionId());
        List<UUID> materials = author ? selection.materialIds() : visible.stream()
                .filter(source -> source.kind() == MeetingDraftSources.SourceKind.MATERIAL).map(MeetingDraftSources.Source::id).toList();
        List<UUID> files = author ? selection.fileIds() : visible.stream()
                .filter(source -> source.kind() == MeetingDraftSources.SourceKind.FILE).map(MeetingDraftSources.Source::id).toList();
        var answers = row.content().interview();
        return new View(row.id(), row.kind(), row.purpose(), row.title(), row.authorMembershipId(), row.content().blocks(), materials,
                files, row.templateVersionId(), template == null ? null : new TemplateReference(
                        template.templateId(), template.version().id(), template.version().title(), template.version().number()),
                visible, answers == null ? null : answers.role(), author ? answers : null,
                row.shared() ? Visibility.TEAM : Visibility.AUTHOR, row.version(), row.sharedVersion());
    }

    private static String templateBody(TeamTemplates.Selection template) {
        return template == null ? null : template.version().body();
    }

    enum Visibility { AUTHOR, TEAM }
    record TemplateReference(UUID templateId, UUID versionId, String title, int number) {}
    record View(UUID id, Kind kind, Purpose meetingPurpose, String title, UUID authorMembershipId, List<Block> blocks,
            List<UUID> sourceMaterialIds, List<UUID> sourceFileIds, UUID templateVersionId, TemplateReference template,
            List<MeetingDraftSources.Source> sources, Role role, Interview interview, Visibility visibility, int version,
            Integer sharedVersion) {}
    record Created(View value, boolean created) {}
    private record Stored(UUID id, UUID teamId, UUID authorMembershipId, Kind kind, Purpose purpose, int version,
            String title, UUID templateVersionId, Content content, boolean shared, Integer sharedVersion) {}
}
