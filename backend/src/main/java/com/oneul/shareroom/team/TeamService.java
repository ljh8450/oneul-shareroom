package com.oneul.shareroom.team;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.team.TeamFailure.Reason.IDEMPOTENCY_KEY_REUSED;
import static com.oneul.shareroom.team.TeamFailure.Reason.NOT_FOUND;

@Service
class TeamService {
    private static final String CREATE_TEAM = "createTeam";
    private final JdbcTemplate jdbc;

    TeamService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(readOnly = true)
    public List<Team> list(UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name, m.role
                FROM memberships m JOIN teams t ON t.id = m.team_id
                WHERE m.account_id = ? AND m.revoked_at IS NULL
                ORDER BY t.created_at DESC, t.id
                """, (row, index) -> team(row), actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedTeam create(UUID actor, UUID requestKey, String name) {
        UUID teamId = UUID.randomUUID();
        byte[] requestHash = digest("/api/teams\n" + name);
        int claimed = jdbc.update("""
                INSERT INTO write_requests (actor_id, operation, request_key, request_hash, result_resource_ids)
                VALUES (?, ?, ?, ?, jsonb_build_array(CAST(? AS uuid)))
                ON CONFLICT (actor_id, operation, request_key) DO NOTHING
                """, actor, CREATE_TEAM, requestKey, requestHash, teamId);
        if (claimed == 0) {
            // A conflicting insert waits for the first writer. The next statement sees its committed result.
            var previous = jdbc.queryForObject("""
                    SELECT request_hash, CAST(result_resource_ids ->> 0 AS uuid) AS team_id
                    FROM write_requests WHERE actor_id = ? AND operation = ? AND request_key = ?
                    """, (row, index) -> new TeamRequest(row.getBytes("request_hash"), row.getObject("team_id", UUID.class)),
                    actor, CREATE_TEAM, requestKey);
            if (!MessageDigest.isEqual(previous.hash(), requestHash)) {
                throw new TeamFailure(IDEMPOTENCY_KEY_REUSED);
            }
            return new CreatedTeam(requireActiveTeam(previous.teamId(), actor), false);
        }

        jdbc.update("INSERT INTO teams (id, name) VALUES (?, ?)", teamId, name);
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), teamId, actor);
        return new CreatedTeam(new Team(teamId, name, Role.LEADER), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TeamDetail detail(UUID teamId, UUID actor) {
        Team team = requireActiveTeam(teamId, actor);
        var members = jdbc.query("""
                SELECT m.id, m.account_id, a.display_name, m.role
                FROM memberships m JOIN accounts a ON a.id = m.account_id
                WHERE m.team_id = ? AND m.revoked_at IS NULL
                ORDER BY (m.role = 'LEADER') DESC, m.joined_at, m.id
                """, (row, index) -> new Member(row.getObject("id", UUID.class), row.getObject("account_id", UUID.class),
                row.getString("display_name"), Role.valueOf(row.getString("role"))), teamId);
        UUID activeInvitation = null;
        if (team.role() == Role.LEADER) {
            activeInvitation = jdbc.queryForList("""
                    SELECT id FROM invitations
                    WHERE team_id = ? AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP
                    """, UUID.class, teamId).stream().findFirst().orElse(null);
        }
        return new TeamDetail(team, members, activeInvitation);
    }

    private Team requireActiveTeam(UUID teamId, UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name, m.role
                FROM teams t JOIN memberships m ON m.team_id = t.id
                WHERE t.id = ? AND m.account_id = ? AND m.revoked_at IS NULL
                """, (row, index) -> team(row), teamId, actor)
                .stream().findFirst().orElseThrow(() -> new TeamFailure(NOT_FOUND));
    }

    private static Team team(ResultSet row) throws SQLException {
        return new Team(row.getObject("id", UUID.class), row.getString("name"), Role.valueOf(row.getString("role")));
    }

    private static byte[] digest(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    enum Role { LEADER, MEMBER }

    record Team(UUID id, String name, Role role) {
    }

    record Member(UUID membershipId, UUID accountId, String displayName, Role role) {
    }

    record TeamDetail(Team team, List<Member> members, UUID activeInvitationId) {
    }

    record CreatedTeam(Team team, boolean created) {
    }

    private record TeamRequest(byte[] hash, UUID teamId) {
    }
}
