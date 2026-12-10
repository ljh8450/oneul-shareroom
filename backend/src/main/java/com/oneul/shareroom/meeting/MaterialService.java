package com.oneul.shareroom.meeting;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.MeetingService.Status;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.INVALID_MEETING_STATE;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
class MaterialService {
    private static final String CREATE_MATERIAL = "createMeetingMaterial";
    private static final String SELECT_MATERIAL = """
            SELECT m.id, m.title, m.kind, m.url, source.id AS source_meeting_id, source.title AS source_meeting_title,
                   author.display_name AS author_display_name
            FROM visible_team_materials m
            LEFT JOIN visible_team_meetings source ON source.team_id = m.team_id AND source.id = m.source_meeting_id
            JOIN accounts author ON author.id = m.created_by
            """;

    private final JdbcTemplate jdbc;
    private final JdbcClient queries;
    private final TeamService teams;
    private final WriteRequests writes;
    private final Clock clock;

    MaterialService(JdbcTemplate jdbc, TeamService teams, WriteRequests writes, Clock clock) {
        this.jdbc = jdbc;
        this.queries = JdbcClient.create(jdbc);
        this.teams = teams;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedMaterial create(UUID teamId, UUID meetingId, UUID actor, UUID key, MaterialWrite request) {
        teams.lockForMember(teamId, actor);
        Status status = jdbc.queryForList("SELECT status FROM visible_team_meetings WHERE team_id = ? AND id = ?",
                String.class, teamId, meetingId).stream().map(Status::valueOf).findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));

        UUID id = UUID.randomUUID();
        String path = "/api/teams/" + teamId + "/meetings/" + meetingId + "/materials";
        // The path, kind and HTTPS URI cannot contain line breaks. The title is the final field.
        String normalized = path + "\n" + request.kind() + "\n" + request.url() + "\n" + request.title();
        var previous = writes.claimSingle(actor, CREATE_MATERIAL, key, normalized, id);
        if (previous.isPresent()) {
            return new CreatedMaterial(findPublic(teamId, previous.get()), false);
        }
        if (status == Status.COMPLETED) {
            teams.lockForLeader(teamId, actor);
        } else if (!status.isOpen()) {
            throw new ApiFailure(INVALID_MEETING_STATE, "취소된 회차에는 자료를 등록할 수 없어요.");
        }

        jdbc.update("""
                INSERT INTO materials (id, team_id, source_meeting_id, kind, title, url, created_by, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, teamId, meetingId, request.kind().name(), request.title(), request.url(), actor,
                Timestamp.from(clock.instant()));
        jdbc.update("""
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                SELECT ?, ?, ?, COALESCE(MAX(position) + 1, 0)
                FROM meeting_materials WHERE team_id = ? AND meeting_id = ?
                """, teamId, meetingId, id, teamId, meetingId);
        return new CreatedMaterial(findPublic(teamId, id), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Material> list(UUID teamId, UUID actor) {
        teams.requireMember(teamId, actor);
        return jdbc.query(SELECT_MATERIAL + """
                WHERE m.team_id = ? AND m.revoked_at IS NULL
                ORDER BY m.created_at DESC, m.id
                LIMIT 50
                """, MaterialService::material, teamId);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String openUrl(UUID teamId, UUID materialId, UUID actor) {
        teams.requireMember(teamId, actor);
        return findPublic(teamId, materialId).url();
    }

    List<Material> listForMeeting(UUID teamId, UUID meetingId) {
        return jdbc.query(SELECT_MATERIAL + """
                JOIN meeting_materials link ON link.team_id = m.team_id AND link.material_id = m.id
                WHERE link.team_id = ? AND link.meeting_id = ? AND m.revoked_at IS NULL
                ORDER BY link.position, m.id
                """, MaterialService::material, teamId, meetingId);
    }

    void requirePublic(UUID teamId, List<UUID> materialIds) {
        if (materialIds.isEmpty()) {
            return;
        }
        long publicCount = queries.sql("""
                SELECT count(*) FROM visible_team_materials
                WHERE team_id = :teamId AND id IN (:ids) AND revoked_at IS NULL
                """).param("teamId", teamId).param("ids", materialIds).query(Long.class).single();
        if (publicCount != materialIds.size()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    List<Material> publicByIds(UUID teamId, List<UUID> ids) {
        if (ids.isEmpty()) return List.of();
        return queries.sql(SELECT_MATERIAL + """
                WHERE m.team_id = :teamId AND m.id IN (:ids) AND m.revoked_at IS NULL
                ORDER BY m.id
                """).param("teamId", teamId).param("ids", ids).query(MaterialService::material).list();
    }

    void linkToNewMeeting(UUID teamId, UUID meetingId, List<UUID> materialIds) {
        var links = new ArrayList<Object[]>(materialIds.size());
        for (UUID materialId : materialIds) {
            links.add(new Object[]{teamId, meetingId, materialId, links.size()});
        }
        jdbc.batchUpdate("""
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                VALUES (?, ?, ?, ?)
                """, links);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(UUID teamId, UUID materialId, UUID actor) {
        teams.lockForLeader(teamId, actor);
        int updated = jdbc.update("""
                UPDATE materials SET revoked_at = ? WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                """, Timestamp.from(clock.instant()), teamId, materialId);
        if (updated == 0 && jdbc.queryForList("SELECT id FROM materials WHERE team_id = ? AND id = ?",
                UUID.class, teamId, materialId).isEmpty()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private Material findPublic(UUID teamId, UUID id) {
        return jdbc.query(SELECT_MATERIAL + "WHERE m.team_id = ? AND m.id = ? AND m.revoked_at IS NULL",
                MaterialService::material, teamId, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private static Material material(ResultSet row, int index) throws SQLException {
        return new Material(row.getObject("id", UUID.class), row.getString("title"),
                Kind.valueOf(row.getString("kind")), row.getString("url"),
                row.getObject("source_meeting_id", UUID.class), row.getString("source_meeting_title"),
                row.getString("author_display_name"));
    }

    enum Kind { TEMPLATE, DECISION, REFERENCE }

    record MaterialWrite(String title, Kind kind, String url) {
    }

    record Material(UUID id, String title, Kind kind, String url, UUID sourceMeetingId, String sourceMeetingTitle,
                    String authorDisplayName) {
    }

    record CreatedMaterial(Material material, boolean created) {
    }
}
