package com.oneul.shareroom.meeting.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.meeting.domain.Meeting.Preparation;
import com.oneul.shareroom.meeting.domain.Meeting.Status;
import com.oneul.shareroom.meeting.domain.MeetingWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.DueKind;
import com.oneul.shareroom.meeting.domain.MeetingWrite.FinalizeWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.PreparationWrite;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.ACTIVE_MEETING_EXISTS;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class MeetingRepository {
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

    MeetingRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
    }

    public void appendPreparation(UUID newId, UUID teamId, UUID meetingId, PreparationWrite request) {
        int position = jdbc.queryForObject("""
                SELECT COALESCE(MAX(position) + 1, 0) FROM preparations WHERE team_id = ? AND meeting_id = ?
                """, Integer.class, teamId, meetingId);
        jdbc.update(INSERT_PREPARATION, preparationValues(newId, teamId, meetingId, request, position));
    }

    public Preparation savedPreparation(Meeting meeting, UUID id) {
        return jdbc.queryForObject(SELECT_PREPARATION + "AND id = ?",
                (row, index) -> {
                    if (row.getTimestamp("revoked_at") != null) throw new ApiFailure(NOT_FOUND);
                    return preparation(row, meeting);
                }, meeting.teamId(), meeting.id(), id);
    }

    public void editPreparation(UUID teamId, UUID meetingId, UUID id, PreparationWrite fields) {
        jdbc.update("""
                UPDATE preparations SET title = ?, assignee_membership_id = ?, due_kind = ?,
                    fixed_due_at = ?, version = version + 1
                WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, fields.title(), fields.assigneeMembershipId(), fields.dueKind().name(), sqlTime(fields.fixedDueAt()),
                teamId, meetingId, id);
    }

    public void revokePreparation(UUID teamId, UUID meetingId, UUID id, Instant now) {
        jdbc.update("""
                UPDATE preparations SET revoked_at = ?, version = version + 1
                WHERE team_id = ? AND meeting_id = ? AND id = ?
                """, sqlTime(now), teamId, meetingId, id);
    }

    public Preparation activePreparation(Meeting meeting, UUID id) {
        return jdbc.query(SELECT_PREPARATION + "AND id = ? AND revoked_at IS NULL",
                (row, index) -> preparation(row, meeting), meeting.teamId(), meeting.id(), id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public int completeMeeting(UUID teamId, UUID meetingId, UUID actor, FinalizeWrite request, Instant now) {
        return jdbc.update("""
                UPDATE meetings
                SET status = 'COMPLETED', summary = ?, completed_at = ?, completed_by = ?,
                    version = version + 1, schedule_revision = schedule_revision + 1, updated_at = ?
                WHERE team_id = ? AND id = ? AND version = ?
                """, request.summary(), Timestamp.from(now), actor, Timestamp.from(now),
                teamId, meetingId, request.expectedVersion());
    }

    public Meeting current(UUID teamId) {
        return jdbc.query(SELECT_MEETING + """
                WHERE m.team_id = ? AND m.status IN ('UNSCHEDULED', 'SCHEDULED')
                """, MeetingRepository::meeting, teamId).stream().findFirst().orElse(null);
    }

    public List<Meeting> recent(UUID teamId) {
        return jdbc.query(SELECT_MEETING + """
                JOIN visible_team_meetings allowed ON allowed.id = m.id AND allowed.team_id = m.team_id
                WHERE m.team_id = ? AND m.status IN ('COMPLETED', 'CANCELED')
                ORDER BY m.updated_at DESC, m.id
                LIMIT 20
                """, MeetingRepository::meeting, teamId);
    }

    public List<Preparation> preparations(Meeting meeting) {
        return jdbc.query(SELECT_PREPARATION + "AND revoked_at IS NULL ORDER BY position, id",
                (row, index) -> preparation(row, meeting), meeting.teamId(), meeting.id());
    }

    public void insertMeeting(UUID teamId, UUID id, UUID previousId, MeetingWrite request, Status status, Instant now) {
        int inserted = jdbc.update("""
                INSERT INTO meetings (id, team_id, previous_meeting_id, title, starts_at, call_url,
                                      status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (team_id) WHERE status IN ('UNSCHEDULED', 'SCHEDULED') DO NOTHING
                """, id, teamId, previousId, request.title(), sqlTime(request.startsAt()), request.callUrl(),
                status.name(), Timestamp.from(now), Timestamp.from(now));
        if (inserted == 0) {
            throw new ApiFailure(ACTIVE_MEETING_EXISTS);
        }
    }

    public void insertPreparations(UUID teamId, UUID meetingId, List<PreparationWrite> items) {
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

    public int saveSchedule(Meeting meeting, Instant startsAt, String callUrl, Status status, boolean scheduleChanged, Instant now) {
        return jdbc.update("""
                UPDATE meetings
                SET starts_at = ?, call_url = ?, status = ?, version = version + 1,
                    schedule_revision = schedule_revision + ?, updated_at = ?
                WHERE team_id = ? AND id = ? AND version = ?
                """, sqlTime(startsAt), callUrl, status.name(), scheduleChanged ? 1 : 0, Timestamp.from(now),
                meeting.teamId(), meeting.id(), meeting.version());
    }

    public long activeAssigneeCount(UUID teamId, Set<UUID> assignees) {
        return queries.sql("""
                SELECT count(*) FROM memberships
                WHERE team_id = :teamId AND id IN (:assignees) AND revoked_at IS NULL
                """).param("teamId", teamId).param("assignees", assignees).query(Long.class).single();
    }

    public Meeting findMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MEETING + """
                JOIN visible_team_meetings allowed ON allowed.id = m.id AND allowed.team_id = m.team_id
                WHERE m.team_id = ? AND m.id = ?
                """, MeetingRepository::meeting, teamId, meetingId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public Meeting writtenMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MEETING + "WHERE m.team_id = ? AND m.id = ?", MeetingRepository::meeting,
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
}
