package com.oneul.shareroom.meeting.live.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.application.MeetingService;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class PresentationStages {
    private static final String SELECT_STAGE = """
            SELECT s.meeting_id, s.team_id, s.status, s.mode, s.draft_id, s.draft_version, s.slide_index, s.version, s.updated_at,
                   m.title AS meeting_title,
                   v.title AS deck_title, jsonb_array_length(v.content->'blocks') AS slide_count,
                   v.content->'blocks'->(s.slide_index - 1) AS slide
            FROM presentation_states s
            JOIN meetings m ON m.team_id = s.team_id AND m.id = s.meeting_id
            JOIN meeting_document_versions v ON v.team_id = s.team_id AND v.draft_id = s.draft_id AND v.version = s.draft_version
            """;
    private static final Stage EMPTY = new Stage(Status.NOT_STARTED, Mode.SLIDES, null, null, null, null, 0, null, null, 1);
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final MeetingEvents events;
    private final ObjectMapper json;
    private final Clock clock;

    PresentationStages(JdbcTemplate jdbc, TeamService teams, MeetingService meetings,
            MeetingEvents events, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.events = events;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Stage get(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        return find(teamId, meetingId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Deck> decks(UUID teamId, UUID meetingId, UUID actor, UUID after, int limit) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query("""
                SELECT d.id, v.version, v.title, jsonb_array_length(v.content->'blocks') AS slide_count
                FROM meeting_document_drafts d JOIN LATERAL (
                    SELECT version, title, content FROM meeting_document_versions WHERE draft_id = d.id AND shared_at IS NOT NULL
                    ORDER BY version DESC LIMIT 1
                ) v ON true
                WHERE d.team_id = ? AND d.meeting_id = ? AND d.kind = 'PRESENTATION' AND (CAST(? AS uuid) IS NULL OR d.id > ?)
                ORDER BY d.id LIMIT ?
                """, PresentationStages::deck, teamId, meetingId, after, after, limit + 1);
        return CatalogPage.of(rows, limit, item -> item.id().toString());
    }

    // One statement snapshot checks membership and reads the associated presentation.
    public LiveStages today(UUID actor) {
        return todayRead(actor).read(jdbc);
    }

    public PreparedRead<LiveStages> todayRead(UUID actor) {
        return PreparedRead.rows(SELECT_STAGE + """
                JOIN memberships member ON member.team_id = s.team_id
                WHERE member.account_id = ? AND member.revoked_at IS NULL AND s.status = 'LIVE'
                    AND m.status IN ('UNSCHEDULED', 'SCHEDULED')
                ORDER BY s.updated_at DESC, s.meeting_id LIMIT 50
                """, (row, index) -> new LiveCard(row.getObject("team_id", UUID.class),
                row.getObject("meeting_id", UUID.class), row.getString("meeting_title"), stage(row)), actor).map(LiveStages::new);
    }

    @Transactional
    public Stage set(UUID teamId, UUID meetingId, UUID actor, Change request) {
        teams.lockForLeader(teamId, actor);
        if (!meetings.findMeeting(teamId, meetingId).status().isOpen()) throw new ApiFailure(INVALID_MEETING_STATE);
        Stage previous = find(teamId, meetingId);
        if (previous.version() != request.expectedVersion()) throw new ApiFailure(VERSION_CONFLICT);
        if (request.status() == Status.ENDED) {
            if (previous.status() != Status.LIVE) throw new ApiFailure(INVALID_MEETING_STATE);
            events.endStage(teamId, meetingId, Timestamp.from(clock.instant()));
            return find(teamId, meetingId);
        }
        if (request.status() != Status.LIVE || request.materialId() == null || request.materialVersion() == null
                || request.slideIndex() == null) throw new ApiFailure(VALIDATION_FAILED);
        if (previous.status() == Status.LIVE && (!Objects.equals(previous.materialId(), request.materialId())
                || !Objects.equals(previous.materialVersion(), request.materialVersion()))) throw new ApiFailure(INVALID_MEETING_STATE);
        Deck deck = requireDeck(teamId, meetingId, request.materialId(), request.materialVersion());
        if (request.slideIndex() > deck.slideCount()) throw new ApiFailure(VALIDATION_FAILED);
        if (previous.status() == Status.LIVE && previous.mode() == request.mode() && previous.slideIndex().equals(request.slideIndex())) {
            return previous;
        }
        jdbc.update("""
                INSERT INTO presentation_states
                    (meeting_id, team_id, draft_id, draft_version, status, mode, slide_index, version, updated_at)
                VALUES (?, ?, ?, ?, 'LIVE', ?, ?, ?, ?)
                ON CONFLICT (meeting_id) DO UPDATE SET draft_id = EXCLUDED.draft_id, draft_version = EXCLUDED.draft_version,
                    status = 'LIVE', mode = EXCLUDED.mode, slide_index = EXCLUDED.slide_index, version = EXCLUDED.version,
                    updated_at = EXCLUDED.updated_at
                """, meetingId, teamId, request.materialId(), request.materialVersion(), request.mode().name(),
                request.slideIndex(), previous.version() + 1, Timestamp.from(clock.instant()));
        events.record(teamId, meetingId, MeetingEvents.Kind.STAGE, meetingId);
        return find(teamId, meetingId);
    }

    Deck requireDeck(UUID teamId, UUID meetingId, UUID id, int version) {
        return jdbc.query("""
                SELECT d.id, v.version, v.title, jsonb_array_length(v.content->'blocks') AS slide_count
                FROM meeting_document_drafts d JOIN meeting_document_versions v ON v.team_id = d.team_id AND v.draft_id = d.id
                WHERE d.team_id = ? AND d.meeting_id = ? AND d.id = ? AND d.kind = 'PRESENTATION'
                    AND v.version = ? AND v.shared_at IS NOT NULL
                """, PresentationStages::deck, teamId, meetingId, id, version)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Stage find(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_STAGE + "WHERE s.team_id = ? AND s.meeting_id = ?",
                (row, index) -> stage(row), teamId, meetingId).stream().findFirst().orElse(EMPTY);
    }

    private Stage stage(ResultSet row) throws SQLException {
        return new Stage(Status.valueOf(row.getString("status")), Mode.valueOf(row.getString("mode")),
                row.getObject("draft_id", UUID.class), row.getInt("draft_version"), row.getInt("slide_index"),
                row.getString("deck_title"), row.getInt("slide_count"),
                json.readValue(row.getString("slide"), MeetingDraftWrite.Block.class),
                row.getTimestamp("updated_at").toInstant(), row.getInt("version"));
    }

    private static Deck deck(ResultSet row, int index) throws SQLException {
        return new Deck(row.getObject("id", UUID.class), row.getInt("version"), row.getString("title"), row.getInt("slide_count"));
    }

    public enum Status { NOT_STARTED, LIVE, ENDED }
    public enum Mode { SLIDES, DISCUSSION }
    public record Change(Status status, Mode mode, UUID materialId, Integer materialVersion, Integer slideIndex, int expectedVersion) {}
    public record Stage(Status status, Mode mode, UUID materialId, Integer materialVersion, Integer slideIndex, String title,
            int slideCount, MeetingDraftWrite.Block slide, Instant updatedAt, int version) {}
    public record Deck(UUID id, int version, String title, int slideCount) {}
    public record LiveCard(UUID teamId, UUID meetingId, String title, Stage stage) {}
    public record LiveStages(List<LiveCard> items) {}
}
