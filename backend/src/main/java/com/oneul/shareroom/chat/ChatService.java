package com.oneul.shareroom.chat;

import java.security.SecureRandom;
import java.util.Base64;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.notice.application.FriendCheer;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Service
public class ChatService {
    public record Friend(UUID id, String displayName, String note, String status) {}
    public record Message(UUID id, long sequence, boolean mine, String name, String body, Instant createdAt,
                          ChatFile file, String invitationStatus) {}
    public record Inbox(UUID viewer, List<Friend> items) {}
    public record History(UUID viewer, List<Message> items, String nextCursor) {}

    private static final int PAGE = 30;
    private final JdbcTemplate db;
    private final TeamService teams;
    private final WriteRequests writes;
    private final Clock clock;
    private final ApplicationEventPublisher events;
    private final FileBodyCache bodies;

    ChatService(JdbcTemplate db, TeamService teams, WriteRequests writes, Clock clock, ApplicationEventPublisher events,
            FileBodyCache bodies) {
        this.bodies = bodies;
        this.db = db;
        this.teams = teams;
        this.writes = writes;
        this.clock = clock;
        this.events = events;
    }

    public Inbox friends(UUID actor) {
        return new Inbox(actor, db.query(FriendListQuery.SELECT + FriendListQuery.ORDER,
                (rs, i) -> FriendListQuery.read(rs), actor));
    }

    public record Invitation(String token, Instant expiresAt) {
        @Override public String toString() { return "Invitation[expiresAt=" + expiresAt + "]"; }
    }
    public record Preview(String displayName, boolean self) {}

    @Transactional
    public Invitation issue(UUID actor) {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        Instant expiry = clock.instant().plusSeconds(86400);
        if (db.update("""
                INSERT INTO friend_invitations (owner_id, token_hash, expires_at)
                SELECT id, ?, ? FROM accounts WHERE id = ? AND deleted_at IS NULL FOR SHARE
                ON CONFLICT (owner_id) DO UPDATE SET token_hash = EXCLUDED.token_hash, expires_at = EXCLUDED.expires_at
                """, sha256(token), Timestamp.from(expiry), actor) != 1) throw new ApiFailure(NOT_FOUND);
        return new Invitation(token, expiry);
    }

    public Preview preview(UUID actor, String token) {
        return db.query("""
                SELECT a.display_name, a.id = ? FROM friend_invitations i JOIN accounts a ON a.id = i.owner_id
                WHERE i.token_hash = ? AND i.expires_at > ? AND a.deleted_at IS NULL
                """, (rs, i) -> new Preview(rs.getString(1), rs.getBoolean(2)), actor, sha256(token), now())
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional
    public void requestByInvitation(UUID actor, String token) {
        // Consume once, only if the request itself also commits.
        UUID owner = db.queryForList("""
                DELETE FROM friend_invitations WHERE token_hash = ? AND expires_at > ? RETURNING owner_id
                """, UUID.class, sha256(token), now()).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        request(actor, owner);
    }

    @Transactional
    public void label(UUID actor, UUID id, String note) {
        requireFriend(actor, id, true);
        db.update("""
                UPDATE friendships SET sender_note = CASE WHEN sender = ? THEN ? ELSE sender_note END,
                    recipient_note = CASE WHEN recipient = ? THEN ? ELSE recipient_note END WHERE id = ?
                """, actor, note, actor, note, id);
    }

    @Transactional
    public void request(UUID actor, UUID peer) {
        if (actor.equals(peer)) throw new ApiFailure(VALIDATION_FAILED);
        var live = db.queryForList("""
                SELECT id FROM accounts WHERE id IN (?, ?) AND deleted_at IS NULL ORDER BY id FOR SHARE
                """, UUID.class, actor, peer);
        if (live.size() != 2) throw new ApiFailure(NOT_FOUND);
        int changed = db.update("""
                INSERT INTO friendships (id, sender, recipient, created_at)
                VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING
                """, UUID.randomUUID(), actor, peer, now());
        if (changed != 1) throw new ApiFailure(VERSION_CONFLICT);
    }

    @Transactional
    public void accept(UUID actor, UUID id) {
        if (db.update("""
                UPDATE friendships SET accepted_at = ?
                WHERE id = ? AND recipient = ? AND ended_at IS NULL AND accepted_at IS NULL
                """, now(), id, actor) != 1) throw new ApiFailure(NOT_FOUND);
    }

    @Transactional
    public void end(UUID actor, UUID id, boolean accepted) {
        // A stale cancel/decline must never remove an already accepted friend.
        if (db.update("""
                UPDATE friendships SET ended_at = ?, sender_note = NULL, recipient_note = NULL
                WHERE id = ? AND (sender = ? OR recipient = ?) AND ended_at IS NULL
                  AND (accepted_at IS NOT NULL) = ?
                """, now(), id, actor, actor, accepted) != 1) throw new ApiFailure(NOT_FOUND);
        if (accepted) db.update("""
                UPDATE invitations i SET revoked_at = ?
                FROM friend_chat_messages c
                WHERE c.friendship_id = ? AND i.id = c.id AND i.accepted_at IS NULL AND i.revoked_at IS NULL
                """, now(), id);
    }

    private UUID requireFriend(UUID actor, UUID id, boolean lock) {
        return db.queryForList("""
                SELECT CASE WHEN sender = ? THEN recipient ELSE sender END FROM friendships
                WHERE id = ? AND (sender = ? OR recipient = ?) AND accepted_at IS NOT NULL AND ended_at IS NULL
                """ + (lock ? " FOR UPDATE" : ""), UUID.class, actor, id, actor, actor)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public History directHistory(UUID actor, UUID friendship, long before, long after) {
        return authorizedHistory(actor, """
                SELECT page.* FROM friendships room
                LEFT JOIN LATERAL (
                SELECT c.id, c.sequence, c.author_id = ?, a.display_name,
                       CASE WHEN i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > ?
                            THEN t.name || ' 팀에 초대했어요.' ELSE c.body END, c.created_at,
                       f.file_name, f.content_type, f.byte_count,
                       CASE WHEN i.id IS NULL THEN NULL WHEN i.accepted_at IS NOT NULL THEN 'ACCEPTED'
                            WHEN i.revoked_at IS NOT NULL THEN 'REVOKED'
                            WHEN i.expires_at <= ? THEN 'EXPIRED' ELSE 'PENDING' END AS invitation_status
                FROM friend_chat_messages c JOIN accounts a ON a.id = c.author_id
                LEFT JOIN chat_attachments f ON f.friend_message_id = c.id
                LEFT JOIN invitations i ON i.id = c.id AND i.created_by = c.author_id
                LEFT JOIN teams t ON t.id = i.team_id
                WHERE c.friendship_id = room.id AND c.sequence < ? AND c.sequence > ?
                ORDER BY c.sequence DESC LIMIT ?
                ) page ON true
                WHERE room.id = ? AND (room.sender = ? OR room.recipient = ?)
                    AND room.accepted_at IS NOT NULL AND room.ended_at IS NULL
                ORDER BY page.sequence DESC
                """, actor, now(), now(), before, after, PAGE + 1, friendship, actor, actor);
    }

    public History teamHistory(UUID actor, UUID team, long before, long after) {
        return authorizedHistory(actor, """
                SELECT page.* FROM teams room
                LEFT JOIN LATERAL (
                SELECT c.id, c.sequence, m.account_id = ?, a.display_name, c.body, c.created_at,
                       f.file_name, f.content_type, f.byte_count, NULL AS invitation_status
                FROM team_chat_messages c
                LEFT JOIN chat_attachments f ON f.team_message_id = c.id
                JOIN memberships m ON m.team_id = c.team_id AND m.id = c.author_membership_id
                JOIN accounts a ON a.id = m.account_id
                WHERE c.team_id = room.id AND c.sequence < ? AND c.sequence > ?
                ORDER BY c.sequence DESC LIMIT ?
                ) page ON true
                WHERE room.id = ? AND EXISTS (SELECT 1 FROM memberships member
                   WHERE member.team_id = room.id AND member.account_id = ? AND member.revoked_at IS NULL)
                ORDER BY page.sequence DESC
                """, actor, before, after, PAGE + 1, team, actor);
    }

    @Transactional
    public void cheer(UUID actor, UUID friendship, UUID key, FriendCheer phrase) {
        UUID recipient = requireFriend(actor, friendship, true);
        if (writes.claimSingle(actor, "sendFriendCheer", key, friendship + "\n" + phrase, friendship).isPresent()) return;
        writes.checkChat(actor, "sendFriendCheer", friendship);
        // The existing inbox trigger queues the recipient's devices. Never write a chat message.
        db.update("""
                INSERT INTO interaction_inbox (account_id,kind,scope_id,friendship_id,event_id)
                VALUES (?, 'FRIEND', ?, ?, ?)
                ON CONFLICT (account_id,kind,scope_id) DO UPDATE SET
                    event_id=excluded.event_id, happened_at=excluded.happened_at, read_at=NULL
                """, recipient, phrase.scope(friendship), friendship, UUID.randomUUID());
    }

    @Transactional
    public UUID sendDirect(UUID actor, UUID friendship, UUID key, String text, ChatFile.Upload file) {
        UUID id = UUID.randomUUID();
        if (!claimDirect(actor, friendship, key, text, file, id)) return null;
        var entry = db.queryForObject("""
                INSERT INTO friend_chat_messages AS posted (id, friendship_id, author_id, body, created_at)
                VALUES (?, ?, ?, ?, ?)
                RETURNING sequence, COALESCE((SELECT max(c.sequence) FROM friend_chat_messages c
                    WHERE c.friendship_id = posted.friendship_id), 0), created_at
                """, (row, n) -> ChatPosted.inserted(row, id, actor, text, file), id, friendship, actor, text, now());
        ChatFile.save(db, bodies, ChatFile.Room.FRIEND, id, file);
        events.publishEvent(new ChatPosted(ChatFile.Room.FRIEND, friendship, entry));
        return id;
    }

    // The room lock guards the claim. Keep the budget and previous sequence in later
    // READ COMMITTED snapshots so they see a writer that finished while we waited.
    private boolean claimDirect(UUID actor, UUID room, UUID key, String text, ChatFile.Upload file, UUID id) {
        try {
            validateMessage(text);
        } catch (ApiFailure invalid) {
            requireFriend(actor, room, true); // Preserve the original 404 before a validation error.
            throw invalid;
        }
        String request = room + "\n" + ChatFile.fingerprint(text, file);
        // Stamp the claim after the row lock is acquired, not before a possible wait.
        // The admission check counts this row in its trailing one-minute window.
        boolean claimed = db.queryForList("""
                WITH room AS (
                    SELECT p.actor FROM friendships f
                    JOIN (VALUES (?::uuid)) p(actor) ON p.actor IN (f.sender, f.recipient)
                    WHERE f.id = ? AND f.accepted_at IS NOT NULL AND f.ended_at IS NULL
                    FOR UPDATE OF f
                ), claimed AS (
                    INSERT INTO write_requests (actor_id, operation, request_key, request_hash,
                                                result_resource_ids, created_at)
                    SELECT actor, 'postFriendChat', ?, ?, jsonb_build_array(?::uuid), clock_timestamp()
                    FROM room
                    ON CONFLICT (actor_id, operation, request_key) DO NOTHING
                    RETURNING 1
                )
                SELECT EXISTS (SELECT 1 FROM claimed) FROM room
                """, Boolean.class, actor, room, key, sha256(request), id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (!claimed) {
            // A conflicting key can have committed after the statement snapshot.
            writes.previousSingle(actor, "postFriendChat", key, request).orElseThrow();
            return false;
        }
        writes.checkChat(actor, "postFriendChat", room);
        if (file != null) writes.checkUpload(actor, file.bytes().length);
        return true;
    }

    @Transactional
    public UUID sendTeam(UUID actor, UUID team, UUID key, String text, ChatFile.Upload file) {
        UUID member = teams.lockForMember(team, actor);
        UUID id = UUID.randomUUID();
        if (!claim(actor, "postTeamChat", team, key, text, file, id)) return null;
        var entry = db.queryForObject("""
                INSERT INTO team_chat_messages (id, team_id, author_membership_id, body, created_at)
                VALUES (?, ?, ?, ?, ?)
                RETURNING sequence, COALESCE((SELECT max(sequence) FROM team_chat_messages WHERE team_id = ?), 0), created_at
                """, (row, n) -> ChatPosted.inserted(row, id, actor, text, file), id, team, member, text, now(), team);
        ChatFile.save(db, bodies, ChatFile.Room.TEAM, id, file);
        events.publishEvent(new ChatPosted(ChatFile.Room.TEAM, team, entry));
        return id;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FileDelivery.Content directFile(UUID actor, UUID friendship, UUID message, UUID cachedVersion) {
        requireFriend(actor, friendship, false);
        return ChatFile.read(db, ChatFile.Room.FRIEND, friendship, message, cachedVersion);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public FileDelivery.Content teamFile(UUID actor, UUID team, UUID message, UUID cachedVersion) {
        teams.requireMember(team, actor);
        return ChatFile.read(db, ChatFile.Room.TEAM, team, message, cachedVersion);
    }

    private static void validateMessage(String text) {
        if (text.isBlank()) throw new ApiFailure(VALIDATION_FAILED);
        boundedText(text, 2000);
    }

    private boolean claim(UUID actor, String operation, UUID scope, UUID key, String text, ChatFile.Upload file, UUID id) {
        validateMessage(text);
        if (writes.claimSingle(actor, operation, key, scope + "\n" + ChatFile.fingerprint(text, file), id).isPresent())
            return false;
        writes.checkChat(actor, operation, scope);
        if (file != null) writes.checkUpload(actor, file.bytes().length);
        return true;
    }

    // A single statement snapshot covers both the grant and the page. No grant yields
    // zero rows. A granted room without matching messages has one NULL lateral row.
    private History authorizedHistory(UUID actor, String query, Object... args) {
        List<Message> messages = db.query(query, rs -> {
            if (!rs.next()) throw new ApiFailure(NOT_FOUND);
            var result = new java.util.ArrayList<Message>();
            do {
                if (rs.getObject(1) != null) result.add(message(rs));
            } while (rs.next());
            return result;
        }, args);
        var page = CatalogPage.of(messages, PAGE, message -> Long.toString(message.sequence()));
        return new History(actor, page.items(), page.nextCursor());
    }

    private Message message(ResultSet rs) throws SQLException {
        return new Message(rs.getObject(1, UUID.class), rs.getLong(2), rs.getBoolean(3), rs.getString(4),
                rs.getString(5), rs.getTimestamp(6).toInstant(), ChatFile.metadata(rs), rs.getString("invitation_status"));
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }
}
