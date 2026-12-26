package com.oneul.shareroom.meeting.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.PreparedRead;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Info;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Kind;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Target;
import com.oneul.shareroom.meeting.domain.Meeting.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class FileVersionRepository {
    public static final String PUBLISHED = "f.revoked_at IS NULL";
    private static final String FILE_COLUMNS = """
            SELECT f.id, f.root_id, f.version, f.source_file_id, f.owner_id, f.team_id, f.meeting_id,
                   f.name, f.content_type, f.size, f.kind, f.created_at, f.revoked_at,
                   NOT EXISTS (SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version) AS latest
            """;
    // The task may have been reassigned, removed, or hidden by the history limit.
    // Never derive today's permissions from the uploader stored on an old version.
    private static final String TASK_COLUMNS = """
            COALESCE(p.title, g.title) AS task_title, m.status AS task_status,
            p.id IS NOT NULL AND p.assignee_membership_id IS NULL AS shared, a.account_id AS assignee
            """;
    static final String ASSIGNMENT_JOINS = """
            LEFT JOIN preparations p ON p.team_id = f.team_id AND p.meeting_id = m.id
                AND p.id = f.preparation_id AND p.revoked_at IS NULL
            LEFT JOIN team_goals g ON g.team_id = f.team_id AND g.id = f.goal_id
            LEFT JOIN memberships a ON a.team_id = f.team_id AND a.id = COALESCE(p.assignee_membership_id, g.owner_id)
                AND a.revoked_at IS NULL
            """;
    private static final String TASK_JOINS = """
            LEFT JOIN visible_team_meetings m ON f.preparation_id IS NOT NULL
                AND m.team_id = f.team_id AND m.id = f.meeting_id
            """ + ASSIGNMENT_JOINS;
    private static final String SELECT_FILE = FILE_COLUMNS + ", f.preparation_id, f.goal_id, " + TASK_COLUMNS
            + "FROM file_assets f\n" + TASK_JOINS;

    private final JdbcTemplate jdbc;

    FileVersionRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<Stored> privateFiles(UUID actor, UUID after, int limit) {
        return privateRead(actor, after, limit).read(jdbc);
    }

    public PreparedRead<List<Stored>> privateRead(UUID actor, UUID after, int limit) {
        return PreparedRead.rows(FILE_COLUMNS + "FROM file_assets f WHERE " + PUBLISHED + """
                 AND f.team_id IS NULL AND f.owner_id = ? AND (CAST(? AS uuid) IS NULL OR f.id > ?)
                 ORDER BY f.id LIMIT ?
                """, FileVersionRepository::stored, actor, after, after, limit + 1);
    }

    public List<Stored> meetingFiles(UUID teamId, UUID meetingId, UUID after, int limit) {
        return jdbc.query(SELECT_FILE + """
                JOIN meeting_file_versions linked ON linked.team_id = f.team_id AND linked.file_id = f.id
                JOIN visible_team_files allowed ON allowed.team_id = f.team_id AND allowed.id = f.id
                WHERE linked.team_id = ? AND linked.meeting_id = ? AND
                """ + PUBLISHED + " AND (CAST(? AS uuid) IS NULL OR f.id > ?) ORDER BY f.id LIMIT ?",
                FileVersionRepository::stored, teamId, meetingId, after, after, limit + 1);
    }

    public List<Stored> latestFiles(UUID teamId, UUID preparationId, UUID goalId, UUID after, int limit) {
        return jdbc.query(SELECT_FILE + "WHERE " + PUBLISHED + """
                 AND f.team_id = ? AND (CAST(? AS uuid) IS NULL OR f.id > ?)
                 AND (CAST(? AS uuid) IS NULL OR f.preparation_id = ?)
                 AND (CAST(? AS uuid) IS NULL OR f.goal_id = ?)
                 AND EXISTS (SELECT 1 FROM visible_team_files allowed WHERE allowed.team_id = f.team_id AND allowed.id = f.id)
                 AND NOT EXISTS (SELECT 1 FROM file_assets newer WHERE newer.root_id = f.root_id AND newer.version > f.version)
                 ORDER BY f.id LIMIT ?
                """, FileVersionRepository::stored, teamId, after, after, preparationId, preparationId, goalId, goalId, limit + 1);
    }

    public Task requireTask(UUID teamId, Target target) {
        Task task = jdbc.queryForObject("SELECT " + TASK_COLUMNS + """
                FROM (VALUES (?::uuid, ?::uuid, ?::uuid, ?::uuid)) f(team_id, meeting_id, preparation_id, goal_id)
                """ + TASK_JOINS, (row, index) -> task(row), teamId, target.meetingId(), target.preparationId(), target.goalId());
        if (task == null) throw new ApiFailure(NOT_FOUND);
        return task;
    }

    public Optional<UUID> matchingPrivateFile(UUID owner, AttachmentUpload request) {
        // Bound detoasting to four current versions. Never return a digest or file data to the caller.
        return jdbc.queryForList("""
                WITH candidates AS MATERIALIZED (
                    SELECT f.id, f.content, f.created_at FROM file_assets f
                    WHERE f.owner_id = ? AND f.team_id IS NULL AND f.meeting_id IS NULL
                      AND f.revoked_at IS NULL AND f.kind = ? AND f.name = ? AND f.content_type = ? AND f.size = ?
                      AND NOT EXISTS (SELECT 1 FROM file_assets n WHERE n.root_id = f.root_id AND n.version > f.version)
                    ORDER BY f.created_at DESC, f.id DESC LIMIT 4
                )
                SELECT id FROM candidates WHERE sha256(content) = ?
                ORDER BY created_at DESC, id DESC LIMIT 1
                """, UUID.class, owner, request.kind().name(), request.name(), request.contentType(),
                request.bytes().length, HexFormat.of().parseHex(request.checksum())).stream().findFirst();
    }

    public void revoke(UUID root, Instant now) {
        jdbc.update("UPDATE file_assets SET revoked_at = ? WHERE root_id = ? AND revoked_at IS NULL",
                Timestamp.from(now), root);
    }

    public byte[] content(UUID id) {
        return jdbc.queryForObject("SELECT content FROM file_assets WHERE id = ?", byte[].class, id);
    }

    public void insert(UUID id, UUID root, UUID parent, int version, UUID owner, UUID teamId, AttachmentUpload request, Instant now) {
        jdbc.update("""
                INSERT INTO file_assets (id, root_id, source_file_id, version, owner_id, team_id, meeting_id, kind,
                    name, content_type, size, content, created_at, preparation_id, goal_id)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, id, root, parent, version, owner, teamId, request.target().meetingId(), request.kind().name(),
                request.name(), request.contentType(), request.bytes().length, request.bytes(), Timestamp.from(now),
                request.target().preparationId(), request.target().goalId());
    }

    public void linkVersion(UUID teamId, UUID meetingId, UUID id) {
        jdbc.update("""
                INSERT INTO meeting_file_versions (team_id, meeting_id, file_id) VALUES (?, ?, ?)
                ON CONFLICT (meeting_id, file_id) DO NOTHING
                """, teamId, meetingId, id);
    }

    public UUID meetingTeam(UUID meetingId) {
        return jdbc.queryForList("SELECT team_id FROM meetings WHERE id = ?", UUID.class, meetingId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public boolean lockOwner(UUID actor) {
        return !jdbc.queryForList("SELECT id FROM accounts WHERE id = ? FOR UPDATE", UUID.class, actor).isEmpty();
    }

    public boolean visible(UUID id, UUID teamId) {
        return !jdbc.queryForList("SELECT id FROM visible_team_files WHERE id = ? AND team_id = ?", UUID.class, id, teamId).isEmpty();
    }

    public Stored find(UUID id) {
        return jdbc.query(SELECT_FILE + "WHERE f.id = ?", FileVersionRepository::stored, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Task task(ResultSet row) throws SQLException {
        String title = row.getString("task_title");
        String status = row.getString("task_status");
        return title == null ? null : new Task(title, status == null ? null : Status.valueOf(status),
                row.getBoolean("shared"), row.getObject("assignee", UUID.class));
    }

    public record Task(String title, Status status, boolean shared, UUID assignee) {
        public boolean canUpload(UUID actor, boolean leader) {
            if (status == Status.CANCELED) return false;
            return leader || (shared ? status.isOpen() : actor.equals(assignee));
        }
    }

    private static Stored stored(ResultSet row, int index) throws SQLException {
        UUID teamId = row.getObject("team_id", UUID.class);
        UUID meetingId = row.getObject("meeting_id", UUID.class);
        var target = teamId == null ? new Target(null, null, null, null)
                : new Target(meetingId == null ? teamId : null, meetingId,
                        row.getObject("preparation_id", UUID.class), row.getObject("goal_id", UUID.class));
        return new Stored(row.getObject("id", UUID.class), row.getObject("root_id", UUID.class),
                row.getObject("source_file_id", UUID.class), row.getInt("version"), row.getObject("owner_id", UUID.class),
                teamId, target, target.task() ? task(row) : null, row.getString("name"),
                row.getString("content_type"), row.getInt("size"), Kind.valueOf(row.getString("kind")),
                row.getTimestamp("created_at").toInstant(), row.getTimestamp("revoked_at") != null, row.getBoolean("latest"));
    }

    public record Stored(UUID id, UUID rootId, UUID sourceId, int version, UUID ownerId, UUID teamId, Target target, Task task, String name,
            String contentType, int size, Kind kind, Instant createdAt, boolean revoked, boolean latest) {
        public Info info(UUID actor, boolean leader) {
            boolean manager = leader || ownerId.equals(actor);
            return new Info(id, rootId, version, name, contentType, size, target.scope(), target.meetingId(), kind, sourceId,
                    createdAt, manager, latest, task == null ? null : target.preparationId(), target.goalId(),
                    task == null ? null : task.title(),
                    target.task() ? manager && latest && task != null && task.canUpload(actor, leader) : null);
        }
    }
}
