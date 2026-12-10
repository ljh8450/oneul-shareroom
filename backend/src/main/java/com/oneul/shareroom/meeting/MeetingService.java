package com.oneul.shareroom.meeting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.entitlement.UsageMetrics;
import com.oneul.shareroom.meeting.MaterialService.Material;
import com.oneul.shareroom.meeting.MeetingWrite.DueKind;
import com.oneul.shareroom.meeting.MeetingWrite.FinalizeWrite;
import com.oneul.shareroom.meeting.MeetingWrite.PreparationWrite;
import com.oneul.shareroom.meeting.MeetingWrite.ScheduleWrite;
import com.oneul.shareroom.push.MeetingReminders;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.ACTIVE_MEETING_EXISTS;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
class MeetingService {
    private static final String FINALIZE_MEETING = "finalizeMeeting";
    private static final String ADD_PREPARATION = "addMeetingPreparation";
    private static final String SELECT_MEETING = """
            SELECT m.id, m.team_id, m.title, m.starts_at, m.call_url, m.status, m.summary, m.completed_at,
                   (SELECT p.id FROM visible_team_meetings p WHERE p.id = m.previous_meeting_id AND p.team_id = m.team_id)
                       AS previous_meeting_id, m.version,
                   (SELECT n.id FROM visible_team_meetings n WHERE n.previous_meeting_id = m.id AND n.team_id = m.team_id)
                       AS next_meeting_id
            FROM meetings m
            """;
    private static final String SELECT_PREPARATION = """
            SELECT id, title, assignee_membership_id, due_kind, fixed_due_at, version, revoked_at
            FROM preparations WHERE team_id = ? AND meeting_id = ?
            """;
    private static final String INSERT_PREPARATION = """
            INSERT INTO preparations (id, team_id, meeting_id, title, assignee_membership_id, due_kind,
                                      fixed_due_at, position)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final TeamService teams;
    private final MaterialService materials;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeetingReminders reminders;
    private final MeetingEvents events;
    private final UsageMetrics metrics;

    MeetingService(JdbcTemplate jdbc, TeamService teams, MaterialService materials, WriteRequests writes,
            ObjectMapper json, Clock clock, MeetingReminders reminders, MeetingEvents events, UsageMetrics metrics) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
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
        requireActiveAssignees(teamId, request.preparations());

        UUID id = UUID.randomUUID();
        insertMeeting(teamId, id, null, request, now);
        insertPreparations(teamId, id, request.preparations());
        return findMeeting(teamId, id);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meeting updateSchedule(UUID teamId, UUID meetingId, UUID actor, ScheduleWrite request) {
        Meeting meeting = requireEditableMeeting(teamId, meetingId, actor, request.expectedVersion());
        Instant now = now();
        if (!Objects.equals(meeting.startsAt(), request.startsAt())) {
            requireFutureStart(request.startsAt(), now);
        }
        return saveSchedule(meeting, request.startsAt(), request.callUrl(), openStatus(request.startsAt()), now);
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
            int position = jdbc.queryForObject("""
                    SELECT COALESCE(MAX(position) + 1, 0) FROM preparations WHERE team_id = ? AND meeting_id = ?
                    """, Integer.class, teamId, meetingId);
            jdbc.update(INSERT_PREPARATION, preparationValues(newId, teamId, meetingId, request, position));
        }
        var saved = jdbc.queryForObject(SELECT_PREPARATION + "AND id = ?",
                (row, index) -> {
                    if (row.getTimestamp("revoked_at") != null) throw new ApiFailure(NOT_FOUND);
                    return preparation(row, meeting);
                }, teamId, meetingId, previous.orElse(newId));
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
        jdbc.update("""
                UPDATE preparations SET title = ?, assignee_membership_id = ?, due_kind = ?,
                    fixed_due_at = ?, version = version + 1
                WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, fields.title(), fields.assigneeMembershipId(), fields.dueKind().name(), sqlTime(fields.fixedDueAt()),
                teamId, meetingId, id);
        return requireOpenPreparation(meeting, id, current.version() + 1);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokePreparation(UUID teamId, UUID meetingId, UUID id, UUID actor, int expectedVersion) {
        teams.lockForLeader(teamId, actor);
        requireOpenPreparation(findMeeting(teamId, meetingId), id, expectedVersion);
        jdbc.update("""
                UPDATE preparations SET revoked_at = ?, version = version + 1
                WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, sqlTime(now()), teamId, meetingId, id);
    }

    private Preparation requireOpenPreparation(Meeting meeting, UUID id, int expectedVersion) {
        var current = jdbc.query(SELECT_PREPARATION + "AND id = ? AND revoked_at IS NULL",
                (row, index) -> preparation(row, meeting), meeting.teamId(), meeting.id(), id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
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
        requireActiveAssignees(teamId, next.preparations());
        materials.requirePublic(teamId, request.materialIds());

        int updated = jdbc.update("""
                UPDATE meetings
                SET status = 'COMPLETED', summary = ?, completed_at = ?, completed_by = ?,
                    version = version + 1, schedule_revision = schedule_revision + 1, updated_at = ?
                WHERE team_id = ? AND id = ? AND version = ?
                """, request.summary(), Timestamp.from(now), actor, Timestamp.from(now),
                teamId, meetingId, request.expectedVersion());
        if (updated != 1) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        reminders.replaceForMeeting(meetingId);
        events.endStage(teamId, meetingId, Timestamp.from(now));

        insertMeeting(teamId, nextId, meetingId, next, now);
        materials.linkToNewMeeting(teamId, nextId, request.materialIds());
        insertPreparations(teamId, nextId, next.preparations());
        metrics.finalized(teamId, meetingId);
        metrics.materialsReused(teamId, nextId, request.materialIds());
        return new FinalizedMeeting(finalizationResult(teamId, meetingId, nextId), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingList list(UUID teamId, UUID actor) {
        teams.requireMember(teamId, actor);
        var current = jdbc.query(SELECT_MEETING + """
                WHERE m.team_id = ? AND m.status IN ('UNSCHEDULED', 'SCHEDULED')
                """, MeetingService::meeting, teamId).stream().findFirst().orElse(null);
        var recent = jdbc.query(SELECT_MEETING + """
                JOIN visible_team_meetings allowed ON allowed.id = m.id AND allowed.team_id = m.team_id
                WHERE m.team_id = ? AND m.status IN ('COMPLETED', 'CANCELED')
                ORDER BY m.updated_at DESC, m.id
                LIMIT 20
                """, MeetingService::meeting, teamId);
        return new MeetingList(current, recent);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingDetail detail(UUID teamId, UUID meetingId, UUID actor) {
        UUID membershipId = teams.requireMember(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        var preparations = jdbc.query(SELECT_PREPARATION + "AND revoked_at IS NULL ORDER BY position, id",
                (row, index) -> preparation(row, meeting), teamId, meetingId);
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

    private void insertMeeting(UUID teamId, UUID id, UUID previousId, MeetingWrite request, Instant now) {
        int inserted = jdbc.update("""
                INSERT INTO meetings (id, team_id, previous_meeting_id, title, starts_at, call_url,
                                      status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (team_id) WHERE status IN ('UNSCHEDULED', 'SCHEDULED') DO NOTHING
                """, id, teamId, previousId, request.title(), sqlTime(request.startsAt()), request.callUrl(),
                openStatus(request.startsAt()).name(), Timestamp.from(now), Timestamp.from(now));
        if (inserted == 0) {
            throw new ApiFailure(ACTIVE_MEETING_EXISTS);
        }
    }

    private void insertPreparations(UUID teamId, UUID meetingId, List<PreparationWrite> items) {
        var preparations = new ArrayList<Object[]>(items.size());
        for (var preparation : items) {
            preparations.add(preparationValues(UUID.randomUUID(), teamId, meetingId, preparation,
                    preparations.size()));
        }
        jdbc.batchUpdate(INSERT_PREPARATION, preparations);
    }

    private static Object[] preparationValues(UUID id, UUID teamId, UUID meetingId, PreparationWrite request,
            int position) {
        return new Object[]{id, teamId, meetingId, request.title(), request.assigneeMembershipId(),
                request.dueKind().name(), sqlTime(request.fixedDueAt()), position};
    }

    private FinalizeResult finalizationResult(UUID teamId, UUID completedId, UUID nextId) {
        return new FinalizeResult(writtenMeeting(teamId, completedId), writtenMeeting(teamId, nextId));
    }

    private Meeting saveSchedule(Meeting meeting, Instant startsAt, String callUrl, Status status, Instant now) {
        boolean scheduleChanged = meeting.status() != status || !Objects.equals(meeting.startsAt(), startsAt);
        if (!scheduleChanged && Objects.equals(meeting.callUrl(), callUrl)) {
            return meeting;
        }
        int updated = jdbc.update("""
                UPDATE meetings
                SET starts_at = ?, call_url = ?, status = ?, version = version + 1,
                    schedule_revision = schedule_revision + ?, updated_at = ?
                WHERE team_id = ? AND id = ? AND version = ?
                """, sqlTime(startsAt), callUrl, status.name(), scheduleChanged ? 1 : 0, Timestamp.from(now),
                meeting.teamId(), meeting.id(), meeting.version());
        if (updated != 1) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        if (scheduleChanged) {
            reminders.replaceForMeeting(meeting.id());
        }
        return writtenMeeting(meeting.teamId(), meeting.id());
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
            long active = queries.sql("""
                    SELECT count(*) FROM memberships
                    WHERE team_id = :teamId AND id IN (:assignees) AND revoked_at IS NULL
                    """).param("teamId", teamId).param("assignees", assignees).query(Long.class).single();
            if (active != assignees.size()) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
        }
    }

    Meeting findMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MEETING + """
                JOIN visible_team_meetings allowed ON allowed.id = m.id AND allowed.team_id = m.team_id
                WHERE m.team_id = ? AND m.id = ?
                """, MeetingService::meeting, teamId, meetingId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Meeting writtenMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MEETING + "WHERE m.team_id = ? AND m.id = ?", MeetingService::meeting,
                teamId, meetingId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Meeting meeting(ResultSet row, int index) throws SQLException {
        return new Meeting(row.getObject("id", UUID.class), row.getObject("team_id", UUID.class),
                row.getString("title"), readTime(row, "starts_at"), row.getString("call_url"),
                Status.valueOf(row.getString("status")), row.getString("summary"), readTime(row, "completed_at"),
                row.getObject("previous_meeting_id", UUID.class), row.getObject("next_meeting_id", UUID.class),
                row.getInt("version"));
    }

    private static Preparation preparation(ResultSet row, Meeting meeting) throws SQLException {
        DueKind dueKind = DueKind.valueOf(row.getString("due_kind"));
        Instant fixedDueAt = readTime(row, "fixed_due_at");
        Instant meetingDueAt = meeting.status() == Status.CANCELED ? null : meeting.startsAt();
        return new Preparation(row.getObject("id", UUID.class), row.getString("title"),
                row.getObject("assignee_membership_id", UUID.class), dueKind, fixedDueAt,
                dueKind == DueKind.FIXED ? fixedDueAt : meetingDueAt, row.getInt("version"));
    }

    private static Instant readTime(ResultSet row, String column) throws SQLException {
        Timestamp timestamp = row.getTimestamp(column);
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Timestamp sqlTime(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    enum Status {
        UNSCHEDULED, SCHEDULED, COMPLETED, CANCELED;

        boolean isOpen() {
            return this == UNSCHEDULED || this == SCHEDULED;
        }
    }

    record Meeting(UUID id, UUID teamId, String title, Instant startsAt, String callUrl, Status status,
            String summary, Instant completedAt, UUID previousMeetingId, UUID nextMeetingId, int version) {
    }

    record Preparation(UUID id, String title, UUID assigneeMembershipId, DueKind dueKind, Instant fixedDueAt,
            Instant dueAt, int version) {
    }

    record AddedPreparation(Preparation preparation, boolean created) {
    }

    record MeetingList(Meeting current, List<Meeting> recent) {
    }

    record FinalizeResult(Meeting meeting, Meeting nextMeeting) {
    }

    record FinalizedMeeting(FinalizeResult result, boolean created) {
    }

    record MeetingDetail(Meeting meeting, List<Material> materials, List<Preparation> preparations,
            boolean reminderEnabled) {
    }

    record ReminderSetting(boolean enabled) {
    }
}
