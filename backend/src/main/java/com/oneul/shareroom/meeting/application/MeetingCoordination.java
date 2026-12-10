package com.oneul.shareroom.meeting.application;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
public class MeetingCoordination {
    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final ObjectMapper json;
    private final Clock clock;

    MeetingCoordination(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, ObjectMapper json, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.json = json;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AvailabilityList availability(UUID teamId, UUID meetingId, UUID actor) {
        teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        return new AvailabilityList(jdbc.query("""
                SELECT a.membership_id, a.candidate_times, a.updated_at
                FROM meeting_availability a JOIN memberships m ON m.team_id = a.team_id AND m.id = a.membership_id
                WHERE a.team_id = ? AND a.meeting_id = ? AND m.revoked_at IS NULL
                ORDER BY a.membership_id
                """, (row, index) -> new Availability(row.getObject("membership_id", UUID.class),
                List.of(json.readValue(row.getString("candidate_times"), Instant[].class)),
                row.getTimestamp("updated_at").toInstant()), teamId, meetingId));
    }

    @Transactional
    public Availability setAvailability(UUID teamId, UUID meetingId, UUID actor, List<Instant> candidates) {
        UUID membershipId = teams.lockForMember(teamId, actor);
        if (!meetings.findMeeting(teamId, meetingId).status().isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        Instant updatedAt = clock.instant().truncatedTo(ChronoUnit.MICROS);
        if (candidates.isEmpty()) {
            jdbc.update("DELETE FROM meeting_availability WHERE team_id = ? AND meeting_id = ? AND membership_id = ?",
                    teamId, meetingId, membershipId);
        } else {
            jdbc.update("""
                    INSERT INTO meeting_availability (team_id, meeting_id, membership_id, candidate_times, updated_at)
                    VALUES (?, ?, ?, CAST(? AS jsonb), ?)
                    ON CONFLICT (meeting_id, membership_id) DO UPDATE
                    SET candidate_times = EXCLUDED.candidate_times, updated_at = EXCLUDED.updated_at
                    """, teamId, meetingId, membershipId, json.writeValueAsString(candidates), Timestamp.from(updatedAt));
        }
        return new Availability(membershipId, candidates, updatedAt);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public AttendanceView attendance(UUID teamId, UUID meetingId, UUID actor) {
        UUID membershipId = teams.requireMember(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        return readAttendance(teamId, meetingId, teams.isLeader(teamId, actor) ? null : membershipId);
    }

    @Transactional
    public AttendanceView setAttendance(UUID teamId, UUID meetingId, UUID actor, AttendanceWrite request) {
        teams.lockForLeader(teamId, actor);
        if (meetings.findMeeting(teamId, meetingId).status() == Meeting.Status.CANCELED) {
            throw new ApiFailure(INVALID_MEETING_STATE);
        }
        var current = readAttendance(teamId, meetingId, null);
        if (current.version() != request.version()) throw new ApiFailure(VERSION_CONFLICT);

        var active = new HashSet<>(current.entries().stream().map(AttendanceEntry::membershipId).toList());
        if (request.entries().stream().anyMatch(entry -> !active.contains(entry.membershipId()))) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        Timestamp confirmedAt = request.confirmed() ? Timestamp.from(clock.instant()) : null;
        jdbc.update("""
                INSERT INTO meeting_attendance_versions (team_id, meeting_id, version, confirmed_at)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (meeting_id) DO UPDATE SET version = EXCLUDED.version, confirmed_at = EXCLUDED.confirmed_at
                """, teamId, meetingId, current.version() + 1, confirmedAt);
        jdbc.update("DELETE FROM meeting_attendance WHERE team_id = ? AND meeting_id = ?", teamId, meetingId);
        jdbc.batchUpdate("""
                INSERT INTO meeting_attendance (team_id, meeting_id, membership_id, status) VALUES (?, ?, ?, ?)
                """, request.entries().stream().map(entry -> new Object[]{teamId, meetingId, entry.membershipId(),
                entry.status().name()}).toList());
        return readAttendance(teamId, meetingId, null);
    }

    private AttendanceView readAttendance(UUID teamId, UUID meetingId, UUID onlyMember) {
        var version = jdbc.query("""
                SELECT version, confirmed_at FROM meeting_attendance_versions WHERE team_id = ? AND meeting_id = ?
                """, (row, index) -> {
            Timestamp confirmedAt = row.getTimestamp("confirmed_at");
            return new AttendanceVersion(row.getInt("version"), confirmedAt == null ? null : confirmedAt.toInstant());
        }, teamId, meetingId).stream().findFirst().orElse(new AttendanceVersion(1, null));
        var entries = jdbc.query("""
                SELECT m.id, COALESCE(a.status, 'UNKNOWN') AS status
                FROM memberships m
                LEFT JOIN meeting_attendance a ON a.team_id = m.team_id AND a.membership_id = m.id AND a.meeting_id = ?
                WHERE m.team_id = ? AND m.revoked_at IS NULL AND (CAST(? AS uuid) IS NULL OR m.id = ?)
                ORDER BY m.id
                """, (row, index) -> new AttendanceEntry(row.getObject("id", UUID.class),
                AttendanceStatus.valueOf(row.getString("status"))), meetingId, teamId, onlyMember, onlyMember);
        return new AttendanceView(version.version(), entries, version.confirmedAt());
    }

    public record Availability(UUID membershipId, List<Instant> candidateTimes, Instant updatedAt) {}
    public record AvailabilityList(List<Availability> items) {}
    public enum AttendanceStatus { PRESENT, ABSENT, UNKNOWN }
    public record AttendanceEntry(UUID membershipId, AttendanceStatus status) {}
    public record AttendanceWrite(int version, List<AttendanceEntry> entries, boolean confirmed) {}
    public record AttendanceView(int version, List<AttendanceEntry> entries, Instant confirmedAt) {}
    private record AttendanceVersion(int version, Instant confirmedAt) {}
}
