package com.oneul.shareroom.meeting.live.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.chat.ChatFile;
import com.oneul.shareroom.meeting.application.MeetingService;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class MeetingConversation {
    private static final String FEEDBACK = """
            SELECT id, sequence, kind, body, anchor, status, author_membership_id, version, created_at
            FROM meeting_feedback WHERE team_id = ? AND meeting_id = ?
            """;
    private static final String CHAT = """
            SELECT id, sequence, author_membership_id, body, created_at, file_name, content_type, byte_count
            FROM meeting_chat_messages m LEFT JOIN chat_attachments f ON f.meeting_message_id = m.id
            WHERE team_id = ? AND meeting_id = ?
            """;
    private static final String BEFORE = " AND sequence < ? ORDER BY sequence DESC LIMIT ?";
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final PresentationStages stages;
    private final MeetingEvents events;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final FileBodyCache bodies;

    MeetingConversation(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, PresentationStages stages,
            MeetingEvents events, WriteRequests writes, ObjectMapper json, Clock clock, FileBodyCache bodies) {
        this.bodies = bodies;
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.stages = stages;
        this.events = events;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Feedback> listFeedback(UUID teamId, UUID meetingId, UUID actor, long before, int limit) {
        requireRead(teamId, meetingId, actor);
        var rows = jdbc.query(FEEDBACK + BEFORE, this::feedback, teamId, meetingId, before, limit + 1);
        return CatalogPage.of(rows, limit, item -> Long.toString(item.sequence()));
    }

    @Transactional
    public Written<Feedback> postFeedback(UUID teamId, UUID meetingId, UUID actor, UUID key, FeedbackWrite request) {
        UUID member = lockForWrite(teamId, meetingId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "postMeetingFeedback", key,
                teamId + "/" + meetingId + "\n" + json.writeValueAsString(request), id);
        if (previous.isPresent()) return new Written<>(requireFeedback(teamId, meetingId, previous.get()), false);
        validateAnchor(teamId, meetingId, request.anchor());
        jdbc.update("""
                INSERT INTO meeting_feedback (id, team_id, meeting_id, author_membership_id, kind, body, anchor, created_at)
                VALUES (?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?)
                """, id, teamId, meetingId, member, request.kind().name(), request.body(),
                json.writeValueAsString(request.anchor()), Timestamp.from(clock.instant()));
        events.record(teamId, meetingId, MeetingEvents.Kind.FEEDBACK, id);
        return new Written<>(requireFeedback(teamId, meetingId, id), true);
    }

    @Transactional
    public Feedback editFeedback(UUID teamId, UUID meetingId, UUID id, UUID actor, FeedbackUpdate update) {
        UUID membership = lockForWrite(teamId, meetingId, actor);
        var current = requireFeedback(teamId, meetingId, id);
        if (!membership.equals(current.authorMembershipId()) && (update.body() != null || !teams.isLeader(teamId, actor))) {
            throw new ApiFailure(FORBIDDEN);
        }
        if (current.version() != update.expectedVersion()) throw new ApiFailure(VERSION_CONFLICT);
        String body = update.body() == null ? current.body() : update.body();
        FeedbackStatus status = update.status() == null ? current.status() : update.status();
        if (current.body().equals(body) && current.status() == status) return current;
        jdbc.update("""
                UPDATE meeting_feedback SET body = ?, status = ?, version = version + 1
                WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, body, status.name(), teamId, meetingId, id);
        events.record(teamId, meetingId, MeetingEvents.Kind.FEEDBACK, id);
        return requireFeedback(teamId, meetingId, id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ChatHistory listChat(UUID teamId, UUID meetingId, UUID actor, long before, long after, int limit) {
        requireRead(teamId, meetingId, actor);
        var rows = jdbc.query(CHAT + " AND sequence > ?" + BEFORE, MeetingConversation::chat,
                teamId, meetingId, after, before, limit + 1);
        var page = CatalogPage.of(rows, limit, item -> Long.toString(item.sequence()));
        return new ChatHistory(actor, page.items(), page.nextCursor());
    }

    @Transactional
    public Written<Chat> postChat(UUID teamId, UUID meetingId, UUID actor, UUID key, String body, ChatFile.Upload file) {
        UUID member = lockForWrite(teamId, meetingId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "postMeetingChat", key,
                teamId + "/" + meetingId + "\n" + ChatFile.fingerprint(body, file), id);
        if (previous.isPresent()) return new Written<>(requireChat(teamId, meetingId, previous.get()), false);
        writes.checkChat(actor, "postMeetingChat", meetingId);
        if (file != null) writes.checkUpload(actor, file.bytes().length);
        jdbc.update("""
                INSERT INTO meeting_chat_messages (id, team_id, meeting_id, author_membership_id, body, created_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, teamId, meetingId, member, body, Timestamp.from(clock.instant()));
        ChatFile.save(jdbc, bodies, ChatFile.Room.MEETING, id, file);
        events.record(teamId, meetingId, MeetingEvents.Kind.CHAT, id);
        return new Written<>(requireChat(teamId, meetingId, id), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FileDelivery.Content chatFile(UUID teamId, UUID meetingId, UUID actor, UUID message, UUID cachedVersion) {
        requireRead(teamId, meetingId, actor);
        return ChatFile.read(jdbc, ChatFile.Room.MEETING, meetingId, message, cachedVersion);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ChatSource noticeSource(UUID teamId, UUID meetingId, UUID actor) {
        if (!teams.isLeader(teamId, actor)) throw new ApiFailure(FORBIDDEN);
        meetings.findMeeting(teamId, meetingId);
        return jdbc.query("""
                SELECT message_id FROM meeting_notice_message_sources WHERE team_id = ? AND meeting_id = ?
                """, (row, index) -> new ChatSource(requireChat(teamId, meetingId, row.getObject("message_id", UUID.class))),
                teamId, meetingId).stream().findFirst().orElse(new ChatSource(null));
    }

    @Transactional
    public ChatSource selectNoticeSource(UUID teamId, UUID meetingId, UUID actor, UUID messageId) {
        teams.lockForLeader(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        Chat message = requireChat(teamId, meetingId, messageId);
        UUID member = teams.requireMember(teamId, actor);
        jdbc.update("""
                INSERT INTO meeting_notice_message_sources (team_id, meeting_id, message_id, selected_by) VALUES (?, ?, ?, ?)
                ON CONFLICT (meeting_id) DO UPDATE SET message_id = EXCLUDED.message_id, selected_by = EXCLUDED.selected_by
                WHERE meeting_notice_message_sources.message_id <> EXCLUDED.message_id
                """, teamId, meetingId, messageId, member);
        return new ChatSource(message);
    }

    Feedback requireFeedback(UUID teamId, UUID meetingId, UUID id) {
        return jdbc.query(FEEDBACK + " AND id = ?", this::feedback, teamId, meetingId, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Chat requireChat(UUID teamId, UUID meetingId, UUID id) {
        return jdbc.query(CHAT + " AND id = ?", MeetingConversation::chat, teamId, meetingId, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private void requireRead(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
    }

    private UUID lockForWrite(UUID teamId, UUID meetingId, UUID actor) {
        UUID member = teams.lockForMember(teamId, actor);
        if (meetings.findMeeting(teamId, meetingId).status() == Meeting.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        return member;
    }

    private void validateAnchor(UUID teamId, UUID meetingId, Anchor anchor) {
        switch (anchor.kind()) {
            case MEETING -> {}
            case SLIDE -> {
                var deck = stages.requireDeck(teamId, meetingId, anchor.referenceId(), anchor.sourceVersion());
                if (anchor.pageOrSlide() > deck.slideCount()) throw new ApiFailure(VALIDATION_FAILED);
            }
            case DOCUMENT -> {
                if (anchor.versionId() != null) validateFile(teamId, meetingId, anchor);
                else {
                    boolean exists = jdbc.queryForObject("""
                            SELECT EXISTS (SELECT 1 FROM meeting_materials link JOIN materials m
                                ON m.team_id = link.team_id AND m.id = link.material_id
                                WHERE link.team_id = ? AND link.meeting_id = ? AND m.id = ? AND m.revoked_at IS NULL)
                            """, Boolean.class, teamId, meetingId, anchor.referenceId());
                    if (!exists || anchor.sourceVersion() != 1) throw new ApiFailure(NOT_FOUND);
                }
            }
            case CAPTURE -> validateFile(teamId, meetingId, anchor);
        }
    }

    private void validateFile(UUID teamId, UUID meetingId, Anchor anchor) {
        String kind = anchor.kind() == AnchorKind.CAPTURE ? "CAPTURE" : "ATTACHMENT";
        boolean exists = jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM meeting_file_versions link JOIN file_assets f
                    ON f.team_id = link.team_id AND f.id = link.file_id
                    WHERE link.team_id = ? AND link.meeting_id = ? AND f.id = ? AND f.root_id = ?
                        AND f.version = ? AND f.kind = ? AND f.revoked_at IS NULL)
                """, Boolean.class, teamId, meetingId, anchor.versionId(), anchor.referenceId(), anchor.sourceVersion(), kind);
        if (!exists) throw new ApiFailure(NOT_FOUND);
    }

    private Feedback feedback(ResultSet row, int index) throws SQLException {
        return new Feedback(row.getObject("id", UUID.class), row.getLong("sequence"),
                FeedbackKind.valueOf(row.getString("kind")), row.getString("body"),
                json.readValue(row.getString("anchor"), Anchor.class), FeedbackStatus.valueOf(row.getString("status")),
                row.getObject("author_membership_id", UUID.class), row.getInt("version"), row.getTimestamp("created_at").toInstant());
    }

    private static Chat chat(ResultSet row, int index) throws SQLException {
        return new Chat(row.getObject("id", UUID.class), row.getLong("sequence"), row.getObject("author_membership_id", UUID.class),
                row.getString("body"), row.getTimestamp("created_at").toInstant(), ChatFile.metadata(row));
    }

    public enum AnchorKind { MEETING, SLIDE, DOCUMENT, CAPTURE }
    public enum FeedbackKind { QUESTION, FEEDBACK }
    public enum FeedbackStatus { OPEN, RESOLVED }
    public record Anchor(AnchorKind kind, UUID referenceId, UUID versionId, Integer sourceVersion, Integer pageOrSlide,
            String paragraph, Double x, Double y) {}
    public record FeedbackWrite(FeedbackKind kind, String body, Anchor anchor) {}
    public record FeedbackUpdate(String body, FeedbackStatus status, int expectedVersion) {}
    public record Feedback(UUID id, long sequence, FeedbackKind kind, String body, Anchor anchor, FeedbackStatus status,
            UUID authorMembershipId, int version, Instant createdAt) {}
    public record Chat(UUID id, long sequence, UUID authorMembershipId, String body, Instant createdAt, ChatFile file) {}
    public record ChatHistory(UUID viewer, List<Chat> items, String nextCursor) {}
    public record ChatSource(Chat message) {}
    public record Written<T>(T value, boolean created) {}
}
