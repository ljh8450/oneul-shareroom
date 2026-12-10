package com.oneul.shareroom.meeting.live.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.application.MeetingService;
import com.oneul.shareroom.meeting.domain.MeetingWrite;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.today.application.TodayService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Service
public class FeedbackTransfers {
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final MeetingConversation conversation;
    private final MeetingEvents events;
    private final TodayService tasks;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    FeedbackTransfers(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, MeetingConversation conversation,
            MeetingEvents events, TodayService tasks, WriteRequests writes, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.conversation = conversation;
        this.events = events;
        this.tasks = tasks;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Result transfer(UUID teamId, UUID meetingId, UUID actor, UUID key, Request request) {
        teams.lockForMember(teamId, actor);
        var meeting = meetings.findMeeting(teamId, meetingId);
        UUID targetRef;
        if (request.target() == Target.MY_TASK) {
            if (request.targetMeetingId() != null) throw new ApiFailure(VALIDATION_FAILED);
            targetRef = actor;
        } else {
            teams.lockForLeader(teamId, actor);
            if (request.targetMeetingId() == null || !Objects.equals(meeting.nextMeetingId(), request.targetMeetingId())) {
                throw new ApiFailure(NOT_FOUND);
            }
            targetRef = request.targetMeetingId();
        }
        writes.claimSingle(actor, "transferMeetingFeedback", key, teamId + "/" + meetingId + "\n"
                + json.writeValueAsString(request), UUID.randomUUID());

        var ids = new LinkedHashSet<UUID>();
        boolean created = false;
        for (UUID sourceId : request.feedbackIds()) {
            var item = conversation.requireFeedback(teamId, meetingId, sourceId);
            var linked = jdbc.query("""
                    SELECT transfer.id, transfer.destination_id FROM feedback_transfer_sources source
                    JOIN feedback_transfers transfer ON transfer.id = source.transfer_id
                    WHERE source.team_id = ? AND source.meeting_id = ? AND source.feedback_id = ?
                        AND source.target = ? AND source.target_ref = ?
                    """, (row, index) -> new Destination(row.getObject("id", UUID.class), row.getObject("destination_id", UUID.class)),
                    teamId, meetingId, sourceId, request.target().name(), targetRef).stream().findFirst();
            if (linked.isPresent()) {
                ids.add(linked.get().destinationId());
                continue;
            }
            byte[] fingerprint = sha256(item.kind().name() + "\n" + item.body());
            var destination = jdbc.query("""
                    SELECT id, destination_id FROM feedback_transfers
                    WHERE team_id = ? AND meeting_id = ? AND target = ? AND target_ref = ? AND fingerprint = ?
                    """, (row, index) -> new Destination(row.getObject("id", UUID.class), row.getObject("destination_id", UUID.class)),
                    teamId, meetingId, request.target().name(), targetRef, fingerprint).stream().findFirst()
                    .orElseGet(() -> createDestination(teamId, meetingId, actor, request.target(), targetRef, item.body(), fingerprint));
            jdbc.update("""
                    INSERT INTO feedback_transfer_sources (team_id, meeting_id, transfer_id, feedback_id,
                        source_version, source_body, target, target_ref) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """, teamId, meetingId, destination.id(), sourceId, item.version(), item.body(), request.target().name(), targetRef);
            ids.add(destination.destinationId());
            created = true;
        }
        if (created && request.target() != Target.MY_TASK) events.record(teamId, meetingId, MeetingEvents.Kind.TRANSFER, meetingId);
        return new Result(new TransferResult(request.feedbackIds(), List.copyOf(ids)), created);
    }

    private Destination createDestination(UUID teamId, UUID sourceMeetingId, UUID actor, Target target, UUID targetRef,
            String body, byte[] fingerprint) {
        UUID transferId = UUID.randomUUID();
        String title = prefix(body, 120).strip();
        if (target != Target.MY_TASK && !meetings.findMeeting(teamId, targetRef).status().isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE, "열린 다음 회차에만 옮길 수 있어요.");
        }
        UUID destination = switch (target) {
            case NEXT_AGENDA -> {
                jdbc.update("""
                        INSERT INTO meeting_followup_agenda (id, team_id, meeting_id, body, created_at) VALUES (?, ?, ?, ?, ?)
                        """, transferId, teamId, targetRef, body, Timestamp.from(clock.instant()));
                events.record(teamId, targetRef, MeetingEvents.Kind.TRANSFER, transferId);
                yield transferId;
            }
            case NEXT_PREPARATION -> {
                var preparation = meetings.addPreparation(teamId, targetRef, actor, transferId,
                        new MeetingWrite.PreparationWrite(title, null, MeetingWrite.DueKind.MEETING_START, null));
                events.record(teamId, targetRef, MeetingEvents.Kind.TRANSFER, preparation.preparation().id());
                yield preparation.preparation().id();
            }
            case MY_TASK -> tasks.createFeedbackTask(actor, transferId, title, prefix(body, 1000));
        };
        jdbc.update("""
                INSERT INTO feedback_transfers (id, team_id, meeting_id, target, target_ref, fingerprint, destination_id, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, transferId, teamId, sourceMeetingId, target.name(), targetRef, fingerprint, destination, Timestamp.from(clock.instant()));
        return new Destination(transferId, destination);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TransferHistory history(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        var meeting = meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query("""
                SELECT transfer.target, transfer.target_ref, transfer.destination_id, transfer.created_at,
                       source.feedback_id, source.source_version, source.source_body
                FROM feedback_transfers transfer JOIN feedback_transfer_sources source ON source.transfer_id = transfer.id
                WHERE transfer.team_id = ? AND transfer.meeting_id = ?
                    AND (transfer.target <> 'MY_TASK' OR transfer.target_ref = ?)
                ORDER BY transfer.created_at DESC, transfer.id, source.feedback_id
                """, (row, index) -> {
            var target = Target.valueOf(row.getString("target"));
            return new TransferItem(row.getObject("feedback_id", UUID.class), row.getInt("source_version"),
                    row.getString("source_body"), target,
                    target == Target.MY_TASK ? null : row.getObject("target_ref", UUID.class),
                    row.getObject("destination_id", UUID.class), row.getTimestamp("created_at").toInstant());
        }, teamId, meetingId, actor);
        return new TransferHistory(meeting.nextMeetingId(), rows);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Agenda agenda(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query("""
                SELECT agenda.id, agenda.body, agenda.created_at, transfer.meeting_id AS source_id
                FROM meeting_followup_agenda agenda JOIN feedback_transfers transfer
                    ON transfer.team_id = agenda.team_id AND transfer.target = 'NEXT_AGENDA' AND transfer.destination_id = agenda.id
                WHERE agenda.team_id = ? AND agenda.meeting_id = ?
                ORDER BY agenda.created_at, agenda.id
                """, (row, index) -> new AgendaItem(row.getObject("id", UUID.class), row.getString("body"),
                row.getObject("source_id", UUID.class), row.getTimestamp("created_at").toInstant()), teamId, meetingId);
        return new Agenda(rows);
    }

    private static String prefix(String text, int limit) {
        if (text.codePointCount(0, text.length()) <= limit) return text;
        return text.substring(0, text.offsetByCodePoints(0, limit));
    }

    public enum Target { NEXT_AGENDA, NEXT_PREPARATION, MY_TASK }
    public record Request(List<UUID> feedbackIds, Target target, UUID targetMeetingId) {}
    public record TransferResult(List<UUID> feedbackIds, List<UUID> createdIds) {}
    public record TransferItem(UUID feedbackId, int sourceVersion, String sourceBody, Target target, UUID targetMeetingId,
            UUID destinationId, Instant createdAt) {}
    public record TransferHistory(UUID nextMeetingId, List<TransferItem> items) {}
    public record AgendaItem(UUID id, String body, UUID sourceMeetingId, Instant createdAt) {}
    public record Agenda(List<AgendaItem> items) {}
    public record Result(TransferResult value, boolean created) {}
    private record Destination(UUID id, UUID destinationId) {}
}
