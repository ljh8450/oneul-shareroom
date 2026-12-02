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
import com.oneul.shareroom.meeting.MaterialService.Material;
import com.oneul.shareroom.meeting.MeetingWrite.DueKind;
import com.oneul.shareroom.meeting.MeetingWrite.PreparationWrite;
import com.oneul.shareroom.meeting.MeetingWrite.ScheduleWrite;
import com.oneul.shareroom.team.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.ACTIVE_MEETING_EXISTS;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
class MeetingService {
    private static final String SELECT_MEETING = """
            SELECT m.id, m.team_id, m.title, m.starts_at, m.call_url, m.status, m.summary, m.completed_at,
                   m.previous_meeting_id, m.version,
                   (SELECT n.id FROM meetings n WHERE n.previous_meeting_id = m.id AND n.team_id = m.team_id)
                       AS next_meeting_id
            FROM meetings m
            """;

    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final TeamService teams;
    private final MaterialService materials;
    private final Clock clock;

    MeetingService(JdbcTemplate jdbc, TeamService teams, MaterialService materials, Clock clock) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
        this.teams = teams;
        this.materials = materials;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Meeting create(UUID teamId, UUID actor, MeetingWrite request) {
        teams.lockForLeader(teamId, actor);
        Instant now = now();
        requireFutureStart(request.startsAt(), now);
        requireActiveAssignees(teamId, request.preparations());

        UUID id = UUID.randomUUID();
        Status status = openStatus(request.startsAt());
        int inserted = jdbc.update("""
                INSERT INTO meetings (id, team_id, title, starts_at, call_url, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (team_id) WHERE status IN ('UNSCHEDULED', 'SCHEDULED') DO NOTHING
                """, id, teamId, request.title(), sqlTime(request.startsAt()), request.callUrl(), status.name(),
                Timestamp.from(now), Timestamp.from(now));
        if (inserted == 0) {
            throw new ApiFailure(ACTIVE_MEETING_EXISTS);
        }

        var preparations = new ArrayList<Object[]>(request.preparations().size());
        for (var preparation : request.preparations()) {
            preparations.add(new Object[]{UUID.randomUUID(), teamId, id, preparation.title(),
                    preparation.assigneeMembershipId(), preparation.dueKind().name(),
                    sqlTime(preparation.fixedDueAt()), preparations.size()});
        }
        jdbc.batchUpdate("""
                INSERT INTO preparations (id, team_id, meeting_id, title, assignee_membership_id, due_kind,
                                          fixed_due_at, position)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, preparations);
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
        return saveSchedule(meeting, meeting.startsAt(), meeting.callUrl(), Status.CANCELED, now());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingList list(UUID teamId, UUID actor) {
        teams.requireMember(teamId, actor);
        var current = jdbc.query(SELECT_MEETING + """
                WHERE m.team_id = ? AND m.status IN ('UNSCHEDULED', 'SCHEDULED')
                """, MeetingService::meeting, teamId).stream().findFirst().orElse(null);
        var recent = jdbc.query(SELECT_MEETING + """
                WHERE m.team_id = ? AND m.status IN ('COMPLETED', 'CANCELED')
                ORDER BY m.updated_at DESC, m.id
                LIMIT 20
                """, MeetingService::meeting, teamId);
        return new MeetingList(current, recent);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public MeetingDetail detail(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        Instant meetingDueAt = meeting.status() == Status.CANCELED ? null : meeting.startsAt();
        var preparations = jdbc.query("""
                SELECT id, title, assignee_membership_id, due_kind, fixed_due_at
                FROM preparations WHERE team_id = ? AND meeting_id = ?
                ORDER BY position, id
                """, (row, index) -> {
                    DueKind dueKind = DueKind.valueOf(row.getString("due_kind"));
                    Instant fixedDueAt = readTime(row, "fixed_due_at");
                    return new Preparation(row.getObject("id", UUID.class), row.getString("title"),
                            row.getObject("assignee_membership_id", UUID.class), dueKind, fixedDueAt,
                            dueKind == DueKind.FIXED ? fixedDueAt : meetingDueAt);
                }, teamId, meetingId);
        return new MeetingDetail(meeting, materials.listForMeeting(teamId, meetingId), preparations);
    }

    private Meeting requireEditableMeeting(UUID teamId, UUID meetingId, UUID actor, int expectedVersion) {
        // Team membership changes and meeting writes use this lock through commit.
        teams.lockForLeader(teamId, actor);
        Meeting meeting = findMeeting(teamId, meetingId);
        if (meeting.version() != expectedVersion) {
            throw new ApiFailure(VERSION_CONFLICT);
        }
        if (!meeting.status().isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        return meeting;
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
        return findMeeting(meeting.teamId(), meeting.id());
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

    private Meeting findMeeting(UUID teamId, UUID meetingId) {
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
            Instant dueAt) {
    }

    record MeetingList(Meeting current, List<Meeting> recent) {
    }

    record MeetingDetail(Meeting meeting, List<Material> materials, List<Preparation> preparations) {
    }
}
