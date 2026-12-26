package com.oneul.shareroom.meeting.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Target;
import com.oneul.shareroom.meeting.domain.FileTrash;
import com.oneul.shareroom.meeting.domain.FileTrash.Item;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;

@Repository
public class FileTrashRepository {
    // Select one entry per root. Even a single active or differently scoped version vetoes recovery.
    private static final String SELECT = """
            SELECT f.id, f.revoked_at, family.versions, latest.name
            FROM file_assets f
            JOIN LATERAL (
                SELECT count(*) AS versions, max(v.version) AS newest,
                       bool_and(v.revoked_at IS NOT DISTINCT FROM f.revoked_at
                            AND v.owner_id = f.owner_id
                            AND v.team_id IS NOT DISTINCT FROM f.team_id
                            AND v.meeting_id IS NOT DISTINCT FROM f.meeting_id
                            AND v.preparation_id IS NOT DISTINCT FROM f.preparation_id
                            AND v.goal_id IS NOT DISTINCT FROM f.goal_id) AS consistent
                FROM file_assets v WHERE v.root_id = f.id
            ) family ON family.consistent
            JOIN file_assets latest ON latest.root_id = f.id AND latest.version = family.newest
            """;
    private static final String TEAM_JOINS = """
            LEFT JOIN visible_team_meetings m ON m.team_id = f.team_id AND m.id = f.meeting_id
            """ + FileVersionRepository.ASSIGNMENT_JOINS;

    // Current assignment (including an open shared preparation) mirrors Task.canUpload.
    private static final String TEAM_ACCESS = """
            AND f.team_id = :team AND (:leader OR f.owner_id = :actor)
            AND (f.meeting_id IS NULL OR m.status <> 'CANCELED')
            AND (f.preparation_id IS NULL OR (p.id IS NOT NULL AND
                    (:leader OR a.account_id = :actor OR
                     (p.assignee_membership_id IS NULL AND m.status IN ('UNSCHEDULED', 'SCHEDULED')))))
            AND (f.goal_id IS NULL OR (g.id IS NOT NULL AND (:leader OR a.account_id = :actor)))
            """;
    private static final String MEETING_SCOPE = """
            AND (f.meeting_id = :meeting OR EXISTS (
                SELECT 1 FROM meeting_file_versions link JOIN file_assets v ON v.id = link.file_id
                WHERE link.team_id = f.team_id AND link.meeting_id = :meeting AND v.root_id = f.id))
            """;

    private final NamedParameterJdbcTemplate db;
    private final Clock clock;

    FileTrashRepository(JdbcTemplate jdbc, Clock clock) {
        db = new NamedParameterJdbcTemplate(jdbc);
        this.clock = clock;
    }

    public List<Item> list(UUID actor, UUID team, boolean leader, Target target, UUID after, int limit, Instant now) {
        return eligible(actor, team, leader, target, after, limit + 1, now, null);
    }

    // FileAssets holds the team or owner lock, serializing restores with edits, revocation and role changes.
    @Transactional(propagation = Propagation.MANDATORY)
    public void restore(UUID actor, UUID team, boolean leader, UUID root, Instant expected) {
        // Lock the root first, in the same order as cleanup. Recheck the time *after* waiting.
        int locked = db.queryForObject("""
                SELECT count(*) FROM (
                    SELECT id FROM file_assets WHERE root_id = :root ORDER BY version FOR UPDATE
                ) versions
                """, Map.of("root", root), Integer.class);
        var rows = eligible(actor, team, leader, null, null, 1, clock.instant(), root);
        if (rows.isEmpty()) throw new ApiFailure(NOT_FOUND);
        var item = rows.getFirst();
        if (!item.revokedAt().equals(expected) || item.versionCount() != locked) throw new ApiFailure(VERSION_CONFLICT);
        int restored = db.update("""
                UPDATE file_assets SET revoked_at = NULL WHERE root_id = :root AND revoked_at = :expected
                """, Map.of("root", root, "expected", Timestamp.from(expected)));
        if (restored != locked) throw new ApiFailure(VERSION_CONFLICT);
    }

    private List<Item> eligible(UUID actor, UUID team, boolean leader, Target target, UUID after, int limit,
                                Instant now, UUID root) {
        var args = new MapSqlParameterSource("actor", actor).addValue("limit", limit)
                .addValue("cutoff", Timestamp.from(FileTrash.cutoff(now)));
        String sql = SELECT + (team == null ? "" : TEAM_JOINS)
                + "WHERE f.id = f.root_id AND f.revoked_at > :cutoff\n";
        if (team == null) {
            sql += "AND f.team_id IS NULL AND f.owner_id = :actor\n";
        } else {
            args.addValue("team", team).addValue("leader", leader);
            sql += TEAM_ACCESS;
        }
        if (root != null) {
            args.addValue("root", root);
            sql += "AND f.id = :root\n";
        } else if (target.preparationId() != null) {
            args.addValue("prep", target.preparationId()).addValue("meeting", target.meetingId());
            sql += "AND f.preparation_id = :prep AND f.meeting_id = :meeting\n";
        } else if (target.goalId() != null) {
            args.addValue("goal", target.goalId());
            sql += "AND f.goal_id = :goal\n";
        } else if (target.meetingId() != null) {
            args.addValue("meeting", target.meetingId());
            sql += MEETING_SCOPE;
        }
        if (after != null) {
            args.addValue("after", after);
            sql += "AND f.id > :after\n";
        }
        return db.query(sql + "ORDER BY f.id LIMIT :limit", args, (row, index) ->
                new Item(row.getObject("id", UUID.class), row.getString("name"),
                        row.getInt("versions"), row.getTimestamp("revoked_at").toInstant()));
    }
}
