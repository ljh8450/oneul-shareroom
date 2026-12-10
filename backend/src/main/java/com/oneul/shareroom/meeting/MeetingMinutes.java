package com.oneul.shareroom.meeting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.notice.Notices;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.api.ApiRequest.timestamp;

@Service
class MeetingMinutes {
    private static final String SELECT_PUBLICATION = """
            SELECT id, meeting_id, draft_id, draft_version, content, published_at
            FROM minutes_publications WHERE team_id = ? AND meeting_id = ?
            """;

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final Notices notices;

    MeetingMinutes(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, WriteRequests writes,
            ObjectMapper json, Clock clock, Notices notices) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
        this.notices = notices;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public DraftResult draft(UUID teamId, UUID meetingId, UUID actor) {
        if (!teams.isLeader(teamId, actor)) throw new ApiFailure(FORBIDDEN);
        meetings.findMeeting(teamId, meetingId);
        return new DraftResult(findDraft(teamId, meetingId));
    }

    @Transactional
    public Draft saveDraft(UUID teamId, UUID meetingId, UUID actor, DraftWrite request) {
        teams.lockForLeader(teamId, actor);
        if (meetings.findMeeting(teamId, meetingId).status() == MeetingService.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        Draft current = findDraft(teamId, meetingId);
        int version = current == null ? 1 : current.version();
        if (version != request.version()) throw new ApiFailure(VERSION_CONFLICT);
        var fields = request.fields();
        String templateTitle = templateTitle(teamId, fields.templateMaterialId());
        assigneeName(teamId, fields.assigneeMembershipId());
        var content = new DraftContent(fields, templateTitle);
        if (current != null && current.content().equals(content)) return current;

        UUID id = current == null ? UUID.randomUUID() : current.id();
        jdbc.update("""
                INSERT INTO meeting_minutes_drafts
                    (id, team_id, meeting_id, version, template_material_id, assignee_membership_id, content)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                ON CONFLICT (meeting_id) DO UPDATE SET version = EXCLUDED.version, content = EXCLUDED.content,
                    template_material_id = EXCLUDED.template_material_id,
                    assignee_membership_id = EXCLUDED.assignee_membership_id
                """, id, teamId, meetingId, version + 1, fields.templateMaterialId(), fields.assigneeMembershipId(),
                json.writeValueAsString(content));
        return new Draft(id, version + 1, content);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Publication publication(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        return jdbc.query(SELECT_PUBLICATION + "ORDER BY draft_version DESC LIMIT 1", this::readPublication,
                teamId, meetingId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Publication publicationById(UUID teamId, UUID meetingId, UUID actor, UUID publicationId) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        return jdbc.query(SELECT_PUBLICATION + "AND id = ?", this::readPublication, teamId, meetingId, publicationId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional
    public Published publish(UUID teamId, UUID meetingId, UUID actor, UUID key, PublishWrite request) {
        teams.lockForLeader(teamId, actor);
        if (meetings.findMeeting(teamId, meetingId).status() != MeetingService.Status.COMPLETED) {
            throw new ApiFailure(INVALID_MEETING_STATE, "회차를 마무리한 뒤 회의록을 게시할 수 있어요.");
        }
        var existing = jdbc.query(SELECT_PUBLICATION + "AND draft_id = ? AND draft_version = ?",
                this::readPublication, teamId, meetingId, request.draftId(), request.version()).stream().findFirst();
        UUID id = existing.isPresent() ? existing.get().id() : UUID.randomUUID();
        String normalized = teamId + "/" + meetingId + "/" + request.draftId() + "/" + request.version();
        var replay = writes.claimSingle(actor, "publishMeetingMinutes", key,
                request.notifyAbsent() ? normalized + "/notifyAbsent" : normalized, id);
        if (existing.isPresent()) {
            if (request.notifyAbsent() && replay.isEmpty()) notices.notifyAbsent(teamId, meetingId, id, actor, null);
            return new Published(existing.get(), false);
        }

        Draft draft = findDraft(teamId, meetingId);
        if (draft == null || !draft.id().equals(request.draftId())) throw new ApiFailure(NOT_FOUND);
        if (draft.version() != request.version()) throw new ApiFailure(VERSION_CONFLICT);
        var fields = draft.content().fields();
        String decision = requiredText(fields.decision(), 4000);
        String assignee = assigneeName(teamId, fields.assigneeMembershipId());
        var blocks = new ArrayList<Block>();
        blocks.add(new Block("결정", decision, null));
        if (assignee != null) blocks.add(new Block("담당", assignee, null));
        if (fields.dueAt() != null) blocks.add(new Block("기한", fields.dueAt().toString(), null));
        if (fields.nextStartsAt() != null) blocks.add(new Block("다음 시각", fields.nextStartsAt().toString(), null));
        var content = new PublicationContent(fields.title(), List.copyOf(blocks), fields.templateMaterialId(),
                draft.content().templateTitle(), fields.assigneeMembershipId());
        jdbc.update("""
                INSERT INTO minutes_publications (id, team_id, meeting_id, draft_id, draft_version, content, published_at)
                VALUES (?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                """, id, teamId, meetingId, draft.id(), draft.version(), json.writeValueAsString(content),
                Timestamp.from(clock.instant()));
        var publication = jdbc.queryForObject(SELECT_PUBLICATION + "AND id = ?", this::readPublication,
                teamId, meetingId, id);
        if (request.notifyAbsent()) notices.notifyAbsent(teamId, meetingId, id, actor, null);
        return new Published(publication, true);
    }

    private Draft findDraft(UUID teamId, UUID meetingId) {
        return jdbc.query("""
                SELECT id, version, content FROM meeting_minutes_drafts WHERE team_id = ? AND meeting_id = ?
                """, (row, index) -> new Draft(row.getObject("id", UUID.class), row.getInt("version"),
                json.readValue(row.getString("content"), DraftContent.class)), teamId, meetingId)
                .stream().findFirst().orElse(null);
    }

    private String templateTitle(UUID teamId, UUID materialId) {
        if (materialId == null) return null;
        return jdbc.queryForList("""
                SELECT title FROM materials WHERE team_id = ? AND id = ? AND kind = 'TEMPLATE' AND revoked_at IS NULL
                """, String.class, teamId, materialId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(VALIDATION_FAILED, "공개된 팀 양식을 선택해 주세요."));
    }

    private String assigneeName(UUID teamId, UUID membershipId) {
        if (membershipId == null) return null;
        return jdbc.queryForList("""
                SELECT a.display_name FROM memberships m JOIN accounts a ON a.id = m.account_id
                WHERE m.team_id = ? AND m.id = ? AND m.revoked_at IS NULL
                """, String.class, teamId, membershipId).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(VALIDATION_FAILED, "현재 팀 멤버를 담당자로 선택해 주세요."));
    }

    private Publication readPublication(ResultSet row, int index) throws SQLException {
        var content = json.readValue(row.getString("content"), PublicationContent.class);
        return new Publication(row.getObject("id", UUID.class), row.getObject("meeting_id", UUID.class),
                row.getObject("draft_id", UUID.class), row.getInt("draft_version"), content.title(), content.blocks(),
                row.getTimestamp("published_at").toInstant());
    }

    static DraftWrite parseDraft(JsonNode body) {
        requireObjectSize(body, 8);
        return new DraftWrite(expectedVersion(body), new DraftFields(
                requiredText(stringValue(body.path("title")), 120), nullableId(body.path("templateMaterialId")),
                boundedText(stringValue(body.path("notes")), 4000), boundedText(stringValue(body.path("decision")), 4000),
                nullableId(body.path("assigneeMembershipId")), timestamp(body.path("dueAt")),
                timestamp(body.path("nextStartsAt"))));
    }

    static PublishWrite parsePublish(JsonNode body) {
        requireObjectSize(body, 3);
        var version = body.path("expectedDraftVersion");
        var notify = body.path("notifyAbsent");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 1
                || !notify.isBoolean()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new PublishWrite(parseUuid(stringValue(body.path("draftId"))), version.asInt(), notify.asBoolean());
    }

    private static UUID nullableId(JsonNode value) {
        return value.isNull() ? null : parseUuid(stringValue(value));
    }

    record DraftFields(String title, UUID templateMaterialId, String notes, String decision, UUID assigneeMembershipId,
            Instant dueAt, Instant nextStartsAt) {}
    record DraftWrite(int version, DraftFields fields) {}
    record DraftContent(DraftFields fields, String templateTitle) {}
    record Draft(UUID id, int version, DraftContent content) {}
    record DraftResult(Draft draft) {}
    record PublishWrite(UUID draftId, int version, boolean notifyAbsent) {}
    record Block(String title, String body, String speakerNotes) {}
    private record PublicationContent(String title, List<Block> blocks, UUID templateMaterialId, String templateTitle,
            UUID assigneeMembershipId) {}
    record Publication(UUID id, UUID meetingId, UUID draftId, int draftVersion, String title, List<Block> blocks,
            Instant publishedAt) {}
    record Published(Publication publication, boolean created) {}
}
