package com.oneul.shareroom.meeting.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.Material;
import com.oneul.shareroom.meeting.domain.Material.Kind;
import com.oneul.shareroom.meeting.domain.Material.MaterialWrite;
import com.oneul.shareroom.meeting.domain.Meeting.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Repository
public class MaterialRepository {
    private static final String SELECT_MATERIAL = """
            SELECT m.id, m.title, m.kind, m.url, source.id AS source_meeting_id, source.title AS source_meeting_title,
                   author.display_name AS author_display_name
            FROM visible_team_materials m
            LEFT JOIN visible_team_meetings source ON source.team_id = m.team_id AND source.id = m.source_meeting_id
            JOIN accounts author ON author.id = m.created_by
            """;

    private final JdbcTemplate jdbc;
    private final JdbcClient queries;

    MaterialRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
    }

    public Status meetingStatus(UUID teamId, UUID meetingId) {
        return jdbc.queryForList("SELECT status FROM visible_team_meetings WHERE team_id = ? AND id = ?",
                String.class, teamId, meetingId).stream().map(Status::valueOf).findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public void insert(UUID teamId, UUID meetingId, UUID id, UUID actor, MaterialWrite request, Instant now) {
        jdbc.update("""
                INSERT INTO materials (id, team_id, source_meeting_id, kind, title, url, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, teamId, meetingId, request.kind().name(), request.title(), request.url(), actor,
                Timestamp.from(now));
        jdbc.update("""
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                SELECT ?, ?, ?, COALESCE(MAX(position) + 1, 0)
                FROM meeting_materials WHERE team_id = ? AND meeting_id = ?
                """, teamId, meetingId, id, teamId, meetingId);
    }

    public List<Material> latest(UUID teamId) {
        return jdbc.query(SELECT_MATERIAL + """
                WHERE m.team_id = ? AND m.revoked_at IS NULL
                ORDER BY m.created_at DESC, m.id
                LIMIT 50
                """, MaterialRepository::material, teamId);
    }

    public List<Material> listForMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MATERIAL + """
                JOIN meeting_materials link ON link.team_id = m.team_id AND link.material_id = m.id
                WHERE link.team_id = ? AND link.meeting_id = ? AND m.revoked_at IS NULL
                ORDER BY link.position, m.id
                """, MaterialRepository::material, teamId, meetingId);
    }

    public long publicCount(UUID teamId, List<UUID> materialIds) {
        return queries.sql("""
                SELECT count(*) FROM visible_team_materials
                WHERE team_id = :teamId AND id IN (:ids) AND revoked_at IS NULL
                """).param("teamId", teamId).param("ids", materialIds).query(Long.class).single();
    }

    public List<Material> publicByIds(UUID teamId, List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return queries.sql(SELECT_MATERIAL + """
                WHERE m.team_id = :teamId AND m.id IN (:ids) AND m.revoked_at IS NULL
                ORDER BY m.id
                """).param("teamId", teamId).param("ids", ids).query(MaterialRepository::material).list();
    }

    public void linkToNewMeeting(UUID teamId, UUID meetingId, List<UUID> materialIds) {
        var links = new ArrayList<Object[]>(materialIds.size());
        for (UUID materialId : materialIds) {
            links.add(new Object[]{teamId, meetingId, materialId, links.size()});
        }
        jdbc.batchUpdate("""
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                VALUES (?, ?, ?, ?)
                """, links);
    }

    public int revoke(UUID teamId, UUID materialId, Instant now) {
        return jdbc.update("""
                UPDATE materials SET revoked_at = ? WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                """, Timestamp.from(now), teamId, materialId);
    }

    public boolean exists(UUID teamId, UUID materialId) {
        return !jdbc.queryForList("SELECT id FROM materials WHERE team_id = ? AND id = ?", UUID.class, teamId, materialId).isEmpty();
    }

    public Material findPublic(UUID teamId, UUID id) {
        return jdbc.query(SELECT_MATERIAL + "WHERE m.team_id = ? AND m.id = ? AND m.revoked_at IS NULL",
                MaterialRepository::material, teamId, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Material material(ResultSet row, int index) throws SQLException {
        return new Material(row.getObject("id", UUID.class), row.getString("title"),
                Kind.valueOf(row.getString("kind")), row.getString("url"),
                row.getObject("source_meeting_id", UUID.class), row.getString("source_meeting_title"),
                row.getString("author_display_name"));
    }
}
