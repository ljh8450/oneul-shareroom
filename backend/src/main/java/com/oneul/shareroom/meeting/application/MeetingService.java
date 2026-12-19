package com.oneul.shareroom.meeting.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.entitlement.application.UsageMetrics;
import com.oneul.shareroom.meeting.domain.Material;
import com.oneul.shareroom.meeting.domain.Meeting.Preparation;
import com.oneul.shareroom.meeting.domain.Meeting.Status;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.domain.MeetingWrite.FinalizeWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.PreparationWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.ScheduleWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite;
import com.oneul.shareroom.meeting.infrastructure.MeetingRepository;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import com.oneul.shareroom.push.application.MeetingReminders;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class MeetingService {
    private static final String FINALIZE_MEETING = "finalizeMeeting";
    private static final String ADD_PREPARATION = "addMeetingPreparation";
    private final MeetingRepository repository;
    private final TeamService teams;
    private final MaterialService materials;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeetingReminders reminders;
    private final MeetingEvents events;
    private final UsageMetrics metrics;

    MeetingService(MeetingRepository repository, TeamService teams, MaterialService materials, WriteRequests writes,
            ObjectMapper json, Clock clock, MeetingReminders reminders, MeetingEvents events, UsageMetrics metrics) {
        this.repository = repository;
        this.teams = teams;
        this.materials = materials;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
        this.reminders = reminders;
        this.events = events;
        this.metrics = metrics;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meeting create(UUID teamId, UUID actor, MeetingWrite request) {
        teams.lockForLeader(teamId, actor);
        Instant now = now();
        requireFutureStart(request.startsAt(), now);
        request = request.resolveStart(now);
        requireActiveAssignees(teamId, request.preparations());

        UUID id = UUID.randomUUID();
        repository.insertMeeting(teamId, id, null, request, openStatus(request.startsAt()), now);
        repository.insertPreparations(teamId, id, request.preparations());
        return findMeeting(teamId, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meeting updateSchedule(UUID teamId, UUID meetingId, UUID actor, ScheduleWrite request) {
        Meeting meeting = requireEditableMeeting(teamId, meetingId, actor, request.expectedVersion());
        Instant now = now();
        if (!Objects.equals(meeting.startsAt(), request.startsAt())) {
            requireFutureStart(request.startsAt(), now);
        }
        Instant start = request.startNow() ? now : request.startsAt();
        return saveSchedule(meeting, start, request.callUrl(), openStatus(start), now);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meeting cancel(UUID teamId, UUID meetingId, UUID actor, int expectedVersion) {
        Meeting meeting = requireEditableMeeting(teamId, meetingId, actor, expectedVersion);
        Instant now = now();
        var canceled = saveSchedule(meeting, meeting.startsAt(), meeting.callUrl(), Status.CANCELED, now);
        events.endStage(teamId, meetingId, Timestamp.from(now));
        return canceled;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AddedPreparation addPreparation(UUID teamId, UUID meetingId, UUID actor, UUID key,
            PreparationWrite request) {
        teams.lockForLeader(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        UUID newId = UUID.randomUUID();
        String path = "/api/teams/" + teamId + "/meetings/" + meetingId + "/preparations";
        String normalized = path + "\n" + json.writeValueAsString(request);
        var previous = writes.claimSingle(actor, ADD_PREPARATION, key, normalized, newId);
        if (previous.isEmpty()) {
            if (!meeting.status().isOpen()) {
                throw new ApiFailure(INVALID_MEETING_STATE, "마무리되거나 취소된 회차에는 준비를 추가할 수 없어요.");
            }
            requireActiveAssignees(teamId, List.of(request));
            repository.appendPreparation(newId, teamId, meetingId, request);
        }
        var saved = repository.savedPreparation(meeting, previous.orElse(newId));
        return new AddedPreparation(saved, previous.isEmpty());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Preparation editPreparation(UUID teamId, UUID meetingId, UUID id, UUID actor,
            MeetingWrite.PreparationUpdate request) {
        teams.lockForLeader(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        Preparation current = requireOpenPreparation(meeting, id, request.expectedVersion());
        PreparationWrite fields = request.fields();
        requireActiveAssignees(teamId, List.of(fields));
        if (fields.equals(new PreparationWrite(current.title(), current.assigneeMembershipId(),
                current.dueKind(), current.fixedDueAt()))) {
            return current;
        }
        repository.editPreparation(teamId, meetingId, id, fields);
        return requireOpenPreparation(meeting, id, current.version() + 1);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokePreparation(UUID teamId, UUID meetingId, UUID id, UUID actor, int expectedVersion) {
        teams.lockForLeader(teamId, actor);
        requireOpenPreparation(findMeeting(teamId, meetingId), id, expectedVersion);
        repository.revokePreparation(teamId, meetingId, id, now());
    }

    private Preparation requireOpenPreparation(Meeting meeting, UUID id, int expectedVersion) {
        var current = repository.activePreparation(meeting, id);
        if (!meeting.status().isOpen()) throw new ApiFailure(INVALID_MEETING_STATE);
        if (current.version() != expectedVersion) throw new ApiFailure(VERSION_CONFLICT);
        return current;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public FinalizedMeeting finalizeMeeting(UUID teamId, UUID meetingId, UUID actor, UUID key, FinalizeWrite request) {
        teams.lockForLeader(teamId, actor);
        UUID nextId = UUID.randomUUID();
        String path = "/api/teams/" + teamId + "/meetings/" + meetingId + "/finalize";
        String normalized = path + "\n" + json.writeValueAsString(request);
        var previous = writes.claim(actor, FINALIZE_MEETING, key, normalized, List.of(meetingId, nextId));
        if (previous.isPresent()) {
            var ids = previous.get();
            return new FinalizedMeeting(finalizationResult(teamId, ids.get(0), ids.get(1)), false);
        }

        Meeting current = findMeeting(teamId, meetingId);
        requireOpenVersion(current, request.expectedVersion());
        Instant now = now();
        MeetingWrite next = request.nextMeeting();
        requireFutureStart(next.startsAt(), now);
        next = next.resolveStart(now);
        requireActiveAssignees(teamId, next.preparations());
        materials.requirePublic(teamId, request.materialIds());

        int updated = repository.completeMeeting(teamId, meetingId, actor, request, now);
        if (updated != 1) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        reminders.replaceForMeeting(meetingId);
        events.endStage(teamId, meetingId, Timestamp.from(now));

        repository.insertMeeting(teamId, nextId, meetingId, next, openStatus(next.startsAt()), now);
        materials.linkToNewMeeting(teamId, nextId, request.materialIds());
        repository.insertPreparations(teamId, nextId, next.preparations());
        metrics.finalized(teamId, meetingId);
        metrics.materialsReused(teamId, nextId, request.materialIds());
        return new FinalizedMeeting(finalizationResult(teamId, meetingId, nextId), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingList list(UUID teamId, UUID actor) {
        teams.requireMember(teamId, actor);
        return new MeetingList(repository.current(teamId), repository.recent(teamId));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingDetail detail(UUID teamId, UUID meetingId, UUID actor) {
        UUID membershipId = teams.requireMember(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        var preparations = repository.preparations(meeting);
        return new MeetingDetail(meeting, materials.listForMeeting(teamId, meetingId), preparations,
                reminders.enabled(meetingId, membershipId));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReminderSetting setReminder(UUID teamId, UUID meetingId, UUID actor, boolean enabled) {
        UUID membershipId = teams.lockForMember(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        reminders.lockAccount(actor);
        Instant now = now();
        if (enabled && (!meeting.status().isOpen()
                || (meeting.startsAt() != null && !meeting.startsAt().isAfter(now)))) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        reminders.setPreference(teamId, meetingId, membershipId, actor, enabled, now);
        return new ReminderSetting(enabled);
    }

    private Meeting requireEditableMeeting(UUID teamId, UUID meetingId, UUID actor, int expectedVersion) {
        // Team membership changes and meeting writes use this lock through commit.
        teams.lockForLeader(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        requireOpenVersion(meeting, expectedVersion);
        return meeting;
    }

    private static void requireOpenVersion(Meeting meeting, int expectedVersion) {
        if (meeting.version() != expectedVersion) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        if (!meeting.status().isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
    }

    private FinalizeResult finalizationResult(UUID teamId, UUID completedId, UUID nextId) {
        return new FinalizeResult(repository.writtenMeeting(teamId, completedId), repository.writtenMeeting(teamId, nextId));
    }

    private Meeting saveSchedule(Meeting meeting, Instant startsAt, String callUrl, Status status, Instant now) {
        boolean scheduleChanged = meeting.status() != status || !Objects.equals(meeting.startsAt(), startsAt);
        if (!scheduleChanged && Objects.equals(meeting.callUrl(), callUrl)) {
            return meeting;
        }
        int updated = repository.saveSchedule(meeting, startsAt, callUrl, status, scheduleChanged, now);
        if (updated != 1) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        if (scheduleChanged) {
            reminders.replaceForMeeting(meeting.id());
        }
        return repository.writtenMeeting(meeting.teamId(), meeting.id());
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    private static void requireFutureStart(Instant startsAt, Instant now) {
        if (startsAt != null && !startsAt.isAfter(now)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private static Status openStatus(Instant startsAt) {
        return startsAt == null ? Status.UNSCHEDULED : Status.SCHEDULED;
    }

    private void requireActiveAssignees(UUID teamId, List<PreparationWrite> preparations) {
        var assignees = new HashSet<UUID>();
        for (var preparation : preparations) {
            if (preparation.assigneeMembershipId() != null) {
                assignees.add(preparation.assigneeMembershipId());
            }
        }
        if (!assignees.isEmpty()) {
            long active = repository.activeAssigneeCount(teamId, assignees);
            if (active != assignees.size()) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
        }
    }

    public Meeting findMeeting(UUID teamId, UUID meetingId) {
        return repository.findMeeting(teamId, meetingId);
    }

    public record AddedPreparation(Preparation preparation, boolean created) {
    }

    public record MeetingList(Meeting current, List<Meeting> recent) {
    }

    public record FinalizeResult(Meeting meeting, Meeting nextMeeting) {
    }

    public record FinalizedMeeting(FinalizeResult result, boolean created) {
    }

    public record MeetingDetail(Meeting meeting, List<Material> materials, List<Preparation> preparations,
            boolean reminderEnabled) {
    }

    public record ReminderSetting(boolean enabled) {
    }
}
