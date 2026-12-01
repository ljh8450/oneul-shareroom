package com.oneul.shareroom.team;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.IDEMPOTENCY_KEY_REUSED;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVITE_UNAVAILABLE;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVITE_USED;
import static com.oneul.shareroom.api.ApiFailure.Reason.LEADER_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class TeamService {
    private static final String CREATE_TEAM = "createTeam";
    private static final Duration INVITE_LIFETIME = Duration.ofHours(24);
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    TeamService(JdbcTemplate jdbc, Clock clock) {
        this.jdbc = jdbc;
        this.clock = clock;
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
                throw new ApiFailure(IDEMPOTENCY_KEY_REUSED);
            }
            return new CreatedTeam(requireActiveMembership(previous.teamId(), actor).team(), false);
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
        Team team = requireActiveMembership(teamId, actor).team();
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
                    WHERE team_id = ? AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at > ?
                    """, UUID.class, teamId, Timestamp.from(now())).stream().findFirst().orElse(null);
        }
        return new TeamDetail(team, members, activeInvitation);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssuedInvitation issueInvitation(UUID teamId, UUID actor) {
        lockForLeader(teamId, actor);
        Instant now = now();
        jdbc.update("""
                UPDATE invitations SET revoked_at = ?
                WHERE team_id = ? AND accepted_at IS NULL AND revoked_at IS NULL
                """, Timestamp.from(now), teamId);

        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        UUID id = UUID.randomUUID();
        Instant expiresAt = now.plus(INVITE_LIFETIME);
        jdbc.update("""
                INSERT INTO invitations (id, team_id, created_by, token_digest, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, teamId, actor, digest(token), Timestamp.from(expiresAt));
        return new IssuedInvitation(id, token, expiresAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeInvitation(UUID teamId, UUID invitationId, UUID actor) {
        lockForLeader(teamId, actor);
        Invitation invitation = lockInvitation(teamId, invitationId);
        if (invitation.acceptedBy() != null) {
            throw new ApiFailure(INVITE_USED);
        }
        if (!invitation.revoked()) {
            jdbc.update("UPDATE invitations SET revoked_at = ? WHERE id = ?", Timestamp.from(now()), invitationId);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Team acceptInvitation(String token, UUID actor) {
        InvitationTarget target = jdbc.query("""
                SELECT id, team_id FROM invitations WHERE token_digest = ?
                """, (row, index) -> new InvitationTarget(row.getObject("id", UUID.class),
                row.getObject("team_id", UUID.class)), digest(token))
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        lockTeam(target.teamId());
        Invitation invitation = lockInvitation(target.teamId(), target.id());
        Optional<Team> current = findActiveMembership(target.teamId(), actor).map(ActiveMembership::team);
        if (invitation.acceptedBy() != null) {
            if (!actor.equals(invitation.acceptedBy())) {
                throw new ApiFailure(INVITE_USED);
            }
            return current.orElseThrow(() -> new ApiFailure(INVITE_USED));
        }
        Instant now = now();
        if (invitation.revoked() || !invitation.expiresAt().isAfter(now)) {
            throw new ApiFailure(INVITE_UNAVAILABLE);
        }
        if (current.isPresent()) {
            return current.get();
        }

        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'MEMBER', ?)
                ON CONFLICT (team_id, account_id) DO UPDATE
                SET revoked_at = NULL, joined_at = EXCLUDED.joined_at, role = EXCLUDED.role
                """, UUID.randomUUID(), target.teamId(), actor, Timestamp.from(now));
        jdbc.update("UPDATE invitations SET accepted_at = ?, accepted_by = ? WHERE id = ?",
                Timestamp.from(now), actor, target.id());
        return requireActiveMembership(target.teamId(), actor).team();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeMembership(UUID teamId, UUID membershipId, UUID actor) {
        lockTeam(teamId);
        var current = requireActiveMembership(teamId, actor);
        if (current.team().role() != Role.LEADER && !current.id().equals(membershipId)) {
            throw new ApiFailure(FORBIDDEN);
        }

        var activeLeader = jdbc.queryForList("""
                SELECT role = 'LEADER' AND revoked_at IS NULL
                FROM memberships WHERE team_id = ? AND id = ?
                """, Boolean.class, teamId, membershipId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (activeLeader) {
            throw new ApiFailure(LEADER_REQUIRED);
        }

        jdbc.update("""
                UPDATE memberships SET revoked_at = ?
                WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                """, Timestamp.from(now()), teamId, membershipId);
    }

    public void requireMember(UUID teamId, UUID actor) {
        requireActiveMembership(teamId, actor);
    }

    public void lockForLeader(UUID teamId, UUID actor) {
        lockTeam(teamId);
        if (requireActiveMembership(teamId, actor).team().role() != Role.LEADER) {
            throw new ApiFailure(FORBIDDEN);
        }
    }

    private void lockTeam(UUID teamId) {
        // Team writes share the lock so membership checks and mutations happen in the same order.
        if (jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, teamId).isEmpty()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private Invitation lockInvitation(UUID teamId, UUID invitationId) {
        return jdbc.query("""
                SELECT expires_at, revoked_at, accepted_by FROM invitations
                WHERE team_id = ? AND id = ? FOR UPDATE
                """, (row, index) -> new Invitation(row.getTimestamp("expires_at").toInstant(),
                row.getTimestamp("revoked_at") != null, row.getObject("accepted_by", UUID.class)), teamId, invitationId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private ActiveMembership requireActiveMembership(UUID teamId, UUID actor) {
        return findActiveMembership(teamId, actor).orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Optional<ActiveMembership> findActiveMembership(UUID teamId, UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name, m.role, m.id AS membership_id
                FROM teams t JOIN memberships m ON m.team_id = t.id
                WHERE t.id = ? AND m.account_id = ? AND m.revoked_at IS NULL
                """, (row, index) -> new ActiveMembership(row.getObject("membership_id", UUID.class), team(row)),
                teamId, actor)
                .stream().findFirst();
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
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

    record IssuedInvitation(UUID id, String token, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedInvitation[id=" + id + ", expiresAt=" + expiresAt + "]";
        }
    }

    private record InvitationTarget(UUID id, UUID teamId) {
    }

    private record Invitation(Instant expiresAt, boolean revoked, UUID acceptedBy) {
    }

    private record TeamRequest(byte[] hash, UUID teamId) {
    }

    private record ActiveMembership(UUID id, Team team) {
    }
}
