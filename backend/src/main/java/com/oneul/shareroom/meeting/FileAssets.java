package com.oneul.shareroom.meeting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Service
class FileAssets {
    static final String PUBLISHED = "f.revoked_at IS NULL";
    private static final String SELECT_FILE = """
            SELECT f.id, f.root_id, f.version, f.source_file_id, f.owner_id, f.team_id, f.meeting_id,
                   f.name, f.content_type, f.size, f.kind, f.created_at, f.revoked_at,
                   NOT EXISTS (SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version) AS latest
            FROM file_assets f
            """;

    private final JdbcTemplate jdbc;
    private final TeamService teams;
    private final MeetingService meetings;
    private final WriteRequests writes;
    private final Clock clock;

    FileAssets(JdbcTemplate jdbc, TeamService teams, MeetingService meetings, WriteRequests writes, Clock clock) {
        this.jdbc = jdbc;
        this.teams = teams;
        this.meetings = meetings;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Info> list(UUID actor, UUID meetingId, UUID after, int limit) {
        if (meetingId == null) {
            var rows = jdbc.query(SELECT_FILE + "WHERE " + PUBLISHED + """
                     AND f.team_id IS NULL AND f.owner_id = ? AND (CAST(? AS uuid) IS NULL OR f.id > ?)
                     ORDER BY f.id LIMIT ?
                    """, FileAssets::stored, actor, after, after, limit + 1);
            return page(rows.stream().map(row -> row.info(actor, false)).toList(), limit);
        }
        UUID teamId = meetingTeam(meetingId);
        boolean leader = teams.isLeader(teamId, actor);
        meetings.findMeeting(teamId, meetingId);
        var rows = jdbc.query(SELECT_FILE + """
                JOIN meeting_file_versions linked ON linked.team_id = f.team_id AND linked.file_id = f.id
                JOIN visible_team_files allowed ON allowed.team_id = f.team_id AND allowed.id = f.id
                WHERE linked.team_id = ? AND linked.meeting_id = ? AND
                """ + PUBLISHED + " AND (CAST(? AS uuid) IS NULL OR f.id > ?) ORDER BY f.id LIMIT ?",
                FileAssets::stored, teamId, meetingId, after, after, limit + 1);
        return page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CatalogPage<Info> latestForTeam(UUID teamId, UUID actor, UUID after, int limit) {
        boolean leader = teams.isLeader(teamId, actor);
        var rows = jdbc.query(SELECT_FILE + "WHERE " + PUBLISHED + """
                 AND f.team_id = ? AND (CAST(? AS uuid) IS NULL OR f.id > ?)
                 AND EXISTS (SELECT 1 FROM visible_team_files allowed WHERE allowed.team_id = f.team_id AND allowed.id = f.id)
                 AND NOT EXISTS (SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version)
                 ORDER BY f.id LIMIT ?
                """, FileAssets::stored, teamId, after, after, limit + 1);
        return page(rows.stream().map(row -> row.info(actor, leader)).toList(), limit);
    }

    @Transactional
    public Written upload(UUID actor, UUID key, AttachmentUpload request) {
        UUID teamId = request.meetingId() == null ? null : meetingTeam(request.meetingId());
        lockScope(teamId, actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "uploadFile", key, fingerprint(null, request), id);
        boolean leader = teamId != null && teams.isLeader(teamId, actor);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        if (teamId != null) requireMeetingWrite(teamId, request.meetingId(), actor);
        return new Written(insert(id, id, null, 1, actor, teamId, request).info(actor, leader), true);
    }

    @Transactional
    public Written replace(UUID actor, UUID sourceId, UUID key, AttachmentUpload request) {
        var source = find(sourceId);
        lockScope(source.teamId(), actor);
        source = find(sourceId);
        if (source.revoked()) throw new ApiFailure(NOT_FOUND);
        boolean leader = requireManager(source, actor);
        if (source.scope() != request.scope() || !Objects.equals(source.meetingId(), request.meetingId())
                || source.kind() != request.kind()) throw new ApiFailure(VALIDATION_FAILED);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "replaceFileVersion", key, fingerprint(sourceId, request), id);
        if (previous.isPresent()) return new Written(findReadable(previous.get(), actor).info(actor, leader), false);
        findReadable(sourceId, actor);
        if (jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM file_assets WHERE source_file_id = ?)",
                Boolean.class, sourceId)) throw new ApiFailure(VERSION_CONFLICT);
        var saved = insert(id, source.rootId(), sourceId, source.version() + 1, source.ownerId(), source.teamId(), request);
        return new Written(saved.info(actor, leader), true);
    }

    @Transactional
    public void link(UUID teamId, UUID meetingId, UUID fileId, UUID actor) {
        teams.lockForLeader(teamId, actor);
        requireMeetingWrite(teamId, meetingId, actor);
        var file = findReadable(fileId, actor);
        if (!teamId.equals(file.teamId())) throw new ApiFailure(NOT_FOUND);
        linkVersion(teamId, meetingId, fileId);
    }

    @Transactional
    public void revoke(UUID id, UUID actor) {
        var file = find(id);
        lockScope(file.teamId(), actor);
        file = find(id);
        requireManager(file, actor);
        jdbc.update("UPDATE file_assets SET revoked_at = ? WHERE root_id = ? AND revoked_at IS NULL",
                Timestamp.from(clock.instant()), file.rootId());
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Content content(UUID id, UUID actor) {
        var file = findReadable(id, actor);
        byte[] bytes = jdbc.queryForObject("SELECT content FROM file_assets WHERE id = ?", byte[].class, id);
        return new Content(file.name(), bytes);
    }

    private Stored insert(UUID id, UUID root, UUID parent, int version, UUID owner, UUID teamId, AttachmentUpload request) {
        jdbc.update("""
                INSERT INTO file_assets (id, root_id, source_file_id, version, owner_id, team_id, meeting_id, kind,
                    name, content_type, size, content, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, root, parent, version, owner, teamId, request.meetingId(), request.kind().name(),
                request.name(), request.contentType(), request.bytes().length, request.bytes(), Timestamp.from(clock.instant()));
        if (teamId != null && parent == null) linkVersion(teamId, request.meetingId(), id);
        return find(id);
    }

    private void linkVersion(UUID teamId, UUID meetingId, UUID id) {
        jdbc.update("""
                INSERT INTO meeting_file_versions (team_id, meeting_id, file_id) VALUES (?, ?, ?)
                ON CONFLICT (meeting_id, file_id) DO NOTHING
                """, teamId, meetingId, id);
    }

    private void requireMeetingWrite(UUID teamId, UUID meetingId, UUID actor) {
        var meeting = meetings.findMeeting(teamId, meetingId);
        if (meeting.status() == MeetingService.Status.CANCELED) throw new ApiFailure(INVALID_MEETING_STATE);
        if (meeting.status() == MeetingService.Status.COMPLETED && !teams.isLeader(teamId, actor)) {
            throw new ApiFailure(FORBIDDEN);
        }
    }

    private UUID meetingTeam(UUID meetingId) {
        return jdbc.queryForList("SELECT team_id FROM meetings WHERE id = ?", UUID.class, meetingId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private void lockScope(UUID teamId, UUID actor) {
        if (teamId != null) {
            teams.lockForMember(teamId, actor);
        } else if (jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", UUID.class, actor).isEmpty()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private boolean requireManager(Stored file, UUID actor) {
        if (file.teamId() == null) {
            if (!file.ownerId().equals(actor)) throw new ApiFailure(NOT_FOUND);
            return false;
        }
        boolean leader = teams.isLeader(file.teamId(), actor);
        if (!leader && !file.ownerId().equals(actor)) throw new ApiFailure(FORBIDDEN);
        return leader;
    }

    private Stored findReadable(UUID id, UUID actor) {
        var file = find(id);
        if (file.revoked() || (file.teamId() == null && !file.ownerId().equals(actor))) throw new ApiFailure(NOT_FOUND);
        if (file.teamId() != null) {
            teams.requireMember(file.teamId(), actor);
            if (jdbc.queryForList("SELECT id FROM visible_team_files WHERE id = ? AND team_id = ?", UUID.class,
                    id, file.teamId()).isEmpty()) throw new ApiFailure(NOT_FOUND);
        }
        return file;
    }

    private Stored find(UUID id) {
        return jdbc.query(SELECT_FILE + "WHERE f.id = ?", FileAssets::stored, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Stored stored(ResultSet row, int index) throws SQLException {
        return new Stored(row.getObject("id", UUID.class), row.getObject("root_id", UUID.class),
                row.getObject("source_file_id", UUID.class), row.getInt("version"), row.getObject("owner_id", UUID.class),
                row.getObject("team_id", UUID.class), row.getObject("meeting_id", UUID.class), row.getString("name"),
                row.getString("content_type"), row.getInt("size"), Kind.valueOf(row.getString("kind")),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("revoked_at") != null, row.getBoolean("latest"));
    }

    private static String fingerprint(UUID source, AttachmentUpload request) {
        return source + "\n" + request.scope() + "\n" + request.meetingId() + "\n" + request.kind()
                + "\n" + request.checksum() + "\n" + request.name();
    }

    private static CatalogPage<Info> page(List<Info> rows, int limit) {
        return CatalogPage.of(rows, limit, file -> file.id().toString());
    }

    enum Scope { PRIVATE, MEETING }
    enum Kind { ATTACHMENT, CAPTURE }

    record Info(UUID id, UUID rootFileId, int version, String name, String contentType, int size,
            Scope scope, UUID meetingId, Kind kind, UUID sourceFileId, Instant createdAt, boolean canManage, boolean latest) {}
    record Written(Info value, boolean created) {}
    record Content(String name, byte[] bytes) {}

    private record Stored(UUID id, UUID rootId, UUID sourceId, int version, UUID ownerId, UUID teamId, UUID meetingId, String name,
            String contentType, int size, Kind kind, Instant createdAt, boolean revoked, boolean latest) {
        Scope scope() {
            return teamId == null ? Scope.PRIVATE : Scope.MEETING;
        }

        Info info(UUID actor, boolean leader) {
            return new Info(id, rootId, version, name, contentType, size, scope(), meetingId, kind, sourceId, createdAt,
                    leader || ownerId.equals(actor), latest);
        }
    }
}
