package com.oneul.shareroom.team.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.chat.ChatPosted;
import com.oneul.shareroom.team.domain.Team;
import com.oneul.shareroom.team.domain.Team.Invitee;
import com.oneul.shareroom.team.domain.Team.Member;
import com.oneul.shareroom.team.domain.Team.Role;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Repository
public class TeamRepository {
    private final JdbcTemplate jdbc;
    private final ApplicationEventPublisher events;

    TeamRepository(JdbcTemplate jdbc, ApplicationEventPublisher events) {
        this.jdbc = jdbc;
        this.events = events;
    }

    public List<Team> list(UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name, m.role
                FROM memberships m JOIN teams t ON t.id = m.team_id
                WHERE m.account_id = ? AND m.revoked_at IS NULL
                ORDER BY t.created_at DESC, t.id
                """, (row, index) -> team(row), actor);
    }

    public void createWithLeader(UUID teamId, String name, UUID actor) {
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, ?)", teamId, name);
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'LEADER', CURRENT_TIMESTAMP)
                """, UUID.randomUUID(), teamId, actor);
    }

    public List<Member> members(UUID teamId) {
        return jdbc.query("""
                SELECT m.id, m.account_id, a.display_name, m.role, m.position_label
                FROM memberships m JOIN accounts a ON a.id = m.account_id
                WHERE m.team_id = ? AND m.revoked_at IS NULL
                ORDER BY (m.role = 'LEADER') DESC, m.joined_at, m.id
                """, (row, index) -> new Member(row.getObject("id", UUID.class), row.getObject("account_id", UUID.class),
                row.getString("display_name"), Role.valueOf(row.getString("role")), row.getString("position_label")), teamId);
    }

    public record ActiveInvitation(UUID id, UUID friendshipId, String friendName) {}

    // A private invitation has no bearer token. ':' is outside the link token alphabet.
    // The marker survives account erasure, which cascades through private conversations.
    public static byte[] friendMarker(UUID invitationId) {
        return sha256("friend:" + invitationId);
    }

    public Optional<ActiveInvitation> activeInvitation(UUID teamId, Instant now) {
        return jdbc.query("""
                SELECT i.id, c.friendship_id, a.display_name, i.token_digest
                FROM invitations i
                LEFT JOIN friend_chat_messages c ON c.id = i.id AND c.author_id = i.created_by
                LEFT JOIN friendships f ON f.id = c.friendship_id
                LEFT JOIN accounts a ON a.id = CASE WHEN f.sender = i.created_by THEN f.recipient ELSE f.sender END
                WHERE i.team_id = ? AND i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > ?
                """, (rs, n) -> {
                    UUID id = rs.getObject(1, UUID.class);
                    UUID friendship = rs.getObject(2, UUID.class);
                    if (friendship == null && Arrays.equals(rs.getBytes(4), friendMarker(id))) return Optional.<ActiveInvitation>empty();
                    return Optional.of(new ActiveInvitation(id, friendship, rs.getString(3)));
                }, teamId, Timestamp.from(now)).stream().findFirst().orElse(Optional.empty());
    }

    public List<Invitee> invitees(UUID teamId, UUID actor) {
        return jdbc.query("""
                SELECT f.id, a.display_name, CASE WHEN f.sender = ? THEN f.sender_note ELSE f.recipient_note END,
                       m.id IS NOT NULL
                FROM friendships f
                JOIN accounts a ON a.id = CASE WHEN f.sender = ? THEN f.recipient ELSE f.sender END
                LEFT JOIN memberships m ON m.team_id = ? AND m.account_id = a.id AND m.revoked_at IS NULL
                WHERE ? IN (f.sender, f.recipient) AND f.ended_at IS NULL AND f.accepted_at IS NOT NULL
                  AND a.deleted_at IS NULL
                ORDER BY m.id IS NOT NULL, a.display_name, f.id
                """, (rs, n) -> new Invitee(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3),
                rs.getBoolean(4)), actor, actor, teamId, actor);
    }

    public UUID lockFriend(UUID actor, UUID friendshipId) {
        return jdbc.queryForList("""
                SELECT CASE WHEN sender = ? THEN recipient ELSE sender END
                FROM friendships WHERE id = ? AND ? IN (sender, recipient)
                  AND accepted_at IS NOT NULL AND ended_at IS NULL FOR UPDATE
                """, UUID.class, actor, friendshipId, actor).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    // Only this server-side insert can pair an invitation and its private message.
    // The message contains only display text and no credentials.
    public void sendFriendInvitation(UUID id, UUID friendshipId, UUID actor, String teamName, Instant now) {
        jdbc.update("""
                INSERT INTO friend_chat_messages (id, friendship_id, author_id, body, created_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, friendshipId, actor, teamName + " 팀에 초대했어요.", Timestamp.from(now));
        events.publishEvent(ChatPosted.invitation(friendshipId));
    }

    public record FriendInvitation(UUID teamId, UUID friendshipId, UUID sender) {}

    public FriendInvitation friendInvitation(UUID id, UUID actor) {
        return jdbc.query("""
                SELECT i.team_id, c.friendship_id, i.created_by
                FROM invitations i
                JOIN friend_chat_messages c ON c.id = i.id AND c.author_id = i.created_by
                JOIN friendships f ON f.id = c.friendship_id
                WHERE i.id = ? AND ? IN (f.sender, f.recipient) AND i.created_by <> ?
                """, (rs, n) -> new FriendInvitation(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class)), id, actor, actor).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public void changePosition(UUID teamId, UUID memberId, String position) {
        if (jdbc.update("""
                UPDATE memberships SET position_label = ? WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                """, position, teamId, memberId) != 1) throw new ApiFailure(NOT_FOUND);
    }

    public void rename(UUID teamId, String name) {
        jdbc.update("UPDATE teams SET name = ? WHERE id = ?", name, teamId);
    }

    public void recordNameChange(UUID teamId, UUID actor, String previous, String name, Instant now) {
        jdbc.update("""
                INSERT INTO team_audit_events (id, team_id, actor_id, kind, previous_name, new_name, occurred_at)
                VALUES (?, ?, ?, 'NAME_CHANGED', ?, ?, ?)
                """, UUID.randomUUID(), teamId, actor, previous, name, Timestamp.from(now));
    }

    public boolean canBecomeLeader(UUID teamId, UUID targetId) {
        return jdbc.queryForList("""
                SELECT id FROM memberships WHERE team_id = ? AND id = ? AND role = 'MEMBER' AND revoked_at IS NULL
                """, UUID.class, teamId, targetId).contains(targetId);
    }

    public void transferRole(UUID previous, UUID targetId) {
        jdbc.update("""
                UPDATE invitations i SET revoked_at = CURRENT_TIMESTAMP
                FROM memberships m, friend_chat_messages c
                WHERE m.id = ? AND m.team_id = i.team_id AND i.id = c.id
                  AND i.accepted_at IS NULL AND i.revoked_at IS NULL
                """, previous);
        // Demote first to satisfy the unique active-leader index. Both changes commit together.
        jdbc.update("UPDATE memberships SET role = 'MEMBER' WHERE id = ?", previous);
        jdbc.update("UPDATE memberships SET role = 'LEADER' WHERE id = ?", targetId);
    }

    public void recordTransfer(UUID teamId, UUID actor, UUID targetId, Instant now) {
        jdbc.update("""
                INSERT INTO team_audit_events (id, team_id, actor_id, kind, target_membership_id, occurred_at)
                VALUES (?, ?, ?, 'LEADER_TRANSFERRED', ?, ?)
                """, UUID.randomUUID(), teamId, actor, targetId, Timestamp.from(now));
    }

    public void revokeOutstandingInvitations(UUID teamId, Instant now) {
        jdbc.update("""
                UPDATE invitations SET revoked_at = ?
                WHERE team_id = ? AND accepted_at IS NULL AND revoked_at IS NULL
                """, Timestamp.from(now), teamId);
    }

    public void insertInvitation(UUID id, UUID teamId, UUID actor, byte[] digest, Instant expiresAt) {
        jdbc.update("""
                INSERT INTO invitations (id, team_id, created_by, token_digest, expires_at)
                VALUES (?, ?, ?, ?, ?)
                """, id, teamId, actor, digest, Timestamp.from(expiresAt));
    }

    public void revokeInvitation(UUID invitationId, Instant now) {
        jdbc.update("UPDATE invitations SET revoked_at = ? WHERE id = ?", Timestamp.from(now), invitationId);
    }

    public InvitationTarget invitationTarget(byte[] digest) {
        return jdbc.query("""
                SELECT id, team_id FROM invitations i WHERE token_digest = ?
                  AND NOT EXISTS (SELECT 1 FROM friend_chat_messages WHERE id = i.id)
                """, (row, index) -> new InvitationTarget(row.getObject("id", UUID.class),
                row.getObject("team_id", UUID.class)), digest)
                .stream().filter(target -> !Arrays.equals(digest, friendMarker(target.id())))
                .findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public void activateMembership(UUID teamId, UUID actor, Instant now) {
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'MEMBER', ?)
                ON CONFLICT (team_id, account_id) DO UPDATE
                SET revoked_at = NULL, joined_at = EXCLUDED.joined_at, role = EXCLUDED.role
                """, UUID.randomUUID(), teamId, actor, Timestamp.from(now));
    }

    public void accept(UUID invitationId, UUID actor, Instant now) {
        jdbc.update("UPDATE invitations SET accepted_at = ?, accepted_by = ? WHERE id = ?",
                Timestamp.from(now), actor, invitationId);
    }

    public boolean isActiveLeader(UUID teamId, UUID membershipId) {
        return jdbc.queryForList("""
                SELECT role = 'LEADER' AND revoked_at IS NULL
                FROM memberships WHERE team_id = ? AND id = ?
                """, Boolean.class, teamId, membershipId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public Optional<UUID> revokeMembership(UUID teamId, UUID membershipId, Instant now) {
        return jdbc.queryForList("""
                UPDATE memberships SET revoked_at = ?, position_label = NULL
                WHERE team_id = ? AND id = ? AND revoked_at IS NULL
                RETURNING account_id
                """, UUID.class, Timestamp.from(now), teamId, membershipId).stream().findFirst();
    }

    public void revokeShares(UUID teamId, UUID membershipId, Instant now) {
        jdbc.update("""
                UPDATE personal_task_shares SET revoked_at = ?
                WHERE team_id = ? AND shared_by_membership_id = ? AND revoked_at IS NULL
                """, Timestamp.from(now), teamId, membershipId);
    }

    public void lockTeam(UUID teamId) {
        // Team writes share the lock so membership checks and mutations happen in the same order.
        if (jdbc.queryForList("SELECT id FROM teams WHERE id = ? FOR UPDATE", UUID.class, teamId).isEmpty()) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    public Invitation lockInvitation(UUID teamId, UUID invitationId) {
        return jdbc.query("""
                SELECT expires_at, revoked_at, accepted_by FROM invitations
                WHERE team_id = ? AND id = ? FOR UPDATE
                """, (row, index) -> new Invitation(row.getTimestamp("expires_at").toInstant(),
                row.getTimestamp("revoked_at") != null, row.getObject("accepted_by", UUID.class)), teamId, invitationId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public Optional<ActiveMembership> findActiveMembership(UUID teamId, UUID actor) {
        return jdbc.query("""
                SELECT t.id, t.name, m.role, m.id AS membership_id
                FROM teams t JOIN memberships m ON m.team_id = t.id
                WHERE t.id = ? AND m.account_id = ? AND m.revoked_at IS NULL
                """, (row, index) -> new ActiveMembership(row.getObject("membership_id", UUID.class), team(row)),
                teamId, actor)
                .stream().findFirst();
    }

    private static Team team(ResultSet row) throws SQLException {
        return new Team(row.getObject("id", UUID.class), row.getString("name"), Role.valueOf(row.getString("role")));
    }

    public record InvitationTarget(UUID id, UUID teamId) {
    }

    public record Invitation(Instant expiresAt, boolean revoked, UUID acceptedBy) {
    }

    public record ActiveMembership(UUID id, Team team) {
    }
}
