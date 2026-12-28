package com.oneul.shareroom.meeting.live.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteBudgets;
import com.oneul.shareroom.meeting.live.infrastructure.MediaIce;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
@EnableScheduling
public class MeetingMedia {
    public record Access(UUID team, UUID meeting, UUID friendship, UUID account, String session) {
        String roomKey() {
            return meeting != null ? "meeting/" + meeting : friendship != null ? "friend/" + friendship : "team/" + team;
        }
    }
    record Grant(UUID membership, Timestamp joined, String sessionKey) {}
    public record Peer(UUID id, UUID membershipId, boolean microphone, boolean camera, boolean screen) {}
    public record Signal(long sequence, UUID sender, String type, String sdp) {}
    public record State(UUID selfId, List<Peer> peers, List<Signal> signals, MediaIce.Configuration ice) {}
    public enum Source { MICROPHONE, CAMERA, SCREEN }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int MAX_SCREEN_SHARES = 3;
    private final JdbcTemplate jdbc;
    private final MediaIce ice;

    private final WriteBudgets budgets;

    MeetingMedia(JdbcTemplate jdbc, MediaIce ice, WriteBudgets budgets) {
        this.jdbc = jdbc;
        this.ice = ice;
        this.budgets = budgets;
    }

    // Serialize room admission, publication and SDP sequence allocation across app instances.
    private Grant lockRoom(Access a) {
        if (a.friendship() != null) {
            return jdbc.query("""
                    SELECT f.accepted_at, s.primary_id FROM friendships f
                    JOIN spring_session s ON s.session_id = ? AND s.principal_name = ?
                        AND NOT s.push_logout_started AND s.expiry_time > EXTRACT(EPOCH FROM clock_timestamp()) * 1000
                    WHERE f.id = ? AND ? IN (f.sender, f.recipient) AND f.accepted_at IS NOT NULL AND f.ended_at IS NULL
                    FOR UPDATE OF f FOR SHARE OF s
                    """, (rs, n) -> new Grant(null, rs.getTimestamp(1), rs.getString(2)),
                    a.session(), a.account().toString(), a.friendship(), a.account()).stream()
                    .findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        }
        if (a.meeting() == null) {
            return jdbc.query("""
                    SELECT m.id, m.joined_at, s.primary_id FROM teams t
                    JOIN memberships m ON m.team_id = t.id AND m.account_id = ? AND m.revoked_at IS NULL
                    JOIN spring_session s ON s.session_id = ? AND s.principal_name = m.account_id::text
                        AND NOT s.push_logout_started AND s.expiry_time > EXTRACT(EPOCH FROM clock_timestamp()) * 1000
                    WHERE t.id = ? FOR UPDATE OF t FOR SHARE OF m, s
                    """, (rs, n) -> new Grant(rs.getObject(1, UUID.class), rs.getTimestamp(2), rs.getString(3)),
                    a.account(), a.session(), a.team()).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        }
        return jdbc.query("""
                SELECT m.id, m.joined_at, s.primary_id FROM meetings r
                JOIN memberships m ON m.team_id = r.team_id AND m.account_id = ? AND m.revoked_at IS NULL
                JOIN spring_session s ON s.session_id = ? AND s.principal_name = m.account_id::text
                    AND NOT s.push_logout_started AND s.expiry_time > EXTRACT(EPOCH FROM clock_timestamp()) * 1000
                WHERE r.team_id = ? AND r.id = ? AND r.status IN ('SCHEDULED', 'UNSCHEDULED')
                FOR UPDATE OF r FOR SHARE OF m, s
                """, (rs, n) -> new Grant(rs.getObject(1, UUID.class), rs.getTimestamp(2), rs.getString(3)),
                a.account(), a.session(), a.team(), a.meeting()).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    @Transactional
    public State join(Access a, UUID key) {
        var grant = lockRoom(a);
        var existing = jdbc.queryForList("""
                SELECT id FROM active_meeting_media_peers WHERE room_key = ? AND session_primary_id = ? AND join_key = ?
                """, UUID.class, a.roomKey(), grant.sessionKey(), key);
        if (!existing.isEmpty()) return state(a, existing.getFirst(), 0);
        // Re-admission from the same login replaces a lost connection even when its DELETE never arrived.
        jdbc.update("DELETE FROM meeting_media_peers WHERE room_key = ? AND session_primary_id = ?", a.roomKey(), grant.sessionKey());
        budgets.call(a.account());
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO meeting_media_peers (id, join_key, meeting_id, team_room, friendship_id, friend_account,
                    membership_id, joined_at, session_primary_id, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, clock_timestamp() + interval '20 seconds')
                """, id, key, a.meeting(), a.meeting() == null ? a.team() : null, a.friendship(),
                a.friendship() != null ? a.account() : null, grant.membership(), grant.joined(), grant.sessionKey());
        return state(a, id, 0);
    }

    private void own(Access a, UUID id) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM active_meeting_media_peers
                    WHERE id = ? AND room_key = ? AND account_id = ? AND session_id = ?)
                """, Boolean.class, id, a.roomKey(), a.account(), a.session()))) throw new ApiFailure(NOT_FOUND);
    }

    private State state(Access a, UUID id, long after) {
        var peers = jdbc.query("""
                SELECT id, coalesce(membership_id, friend_account), microphone, camera, screen FROM active_meeting_media_peers
                WHERE room_key = ? ORDER BY id
                """, (rs, n) -> new Peer(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getBoolean(3), rs.getBoolean(4), rs.getBoolean(5)), a.roomKey());
        var signals = jdbc.query("""
                SELECT s.sequence, s.sender, s.kind, s.sdp FROM meeting_media_signals s
                JOIN active_meeting_media_peers p ON p.id = s.sender AND p.room_key = ?
                WHERE s.recipient = ? AND s.sequence > ? ORDER BY s.sequence
                """, (rs, n) -> new Signal(rs.getLong(1), rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)),
                a.roomKey(), id, after);
        return new State(id, peers, signals, ice.forPeer(id));
    }

    @Transactional
    public State sync(Access a, UUID id, long after) {
        if (after < 0) throw new ApiFailure(VALIDATION_FAILED);
        lockRoom(a);
        own(a, id);
        jdbc.update("UPDATE meeting_media_peers SET expires_at = clock_timestamp() + interval '20 seconds' WHERE id = ?", id);
        return state(a, id, after);
    }

    @Transactional
    public void publish(Access a, UUID id, Source source, boolean enabled) {
        var grant = lockRoom(a);
        own(a, id);
        if (source == Source.SCREEN && enabled) {
            // An abandoned or revoked screen lease must not block the next presenter.
            jdbc.update("""
                    UPDATE meeting_media_peers p SET screen = FALSE WHERE room_key = ? AND screen
                    AND NOT EXISTS (SELECT 1 FROM active_meeting_media_peers live WHERE live.id = p.id)
                    """, a.roomKey());
            // The room lock serializes claims across devices and instances. Repeating the
            // same publication costs no extra slot, even when all three are occupied.
            UUID publisher = grant.membership() == null ? a.account() : grant.membership();
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT count(*) >= ? OR bool_or(coalesce(membership_id, friend_account) = ?) IS TRUE
                    FROM meeting_media_peers WHERE room_key = ? AND screen AND id <> ?
                    """, Boolean.class, MAX_SCREEN_SHARES, publisher, a.roomKey(), id))) throw new ApiFailure(SCREEN_IN_USE);
        }
        String column = source.name().toLowerCase(Locale.ROOT);
        if (source == Source.SCREEN) jdbc.update("DELETE FROM native_screen_grants WHERE peer_id = ?", id);
        jdbc.update("UPDATE meeting_media_peers SET " + column + " = ? WHERE id = ?", enabled, id);
    }

    // A device receives only this publication's random grant. The login remains in Chrome.
    @Transactional
    public String startNativeScreen(Access room, UUID id) {
        publish(room, id, Source.SCREEN, true);
        byte[] entropy = new byte[32];
        RANDOM.nextBytes(entropy);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        jdbc.update("INSERT INTO native_screen_grants(peer_id, grant_hash) VALUES (?, ?)", id, hash(token));
        return token;
    }

    private static byte[] hash(String token) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.US_ASCII));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Transactional
    public List<UUID> checkNativeScreen(String token, boolean stop) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw new ApiFailure(AUTH_REQUIRED);
        byte[] digest = hash(token);
        var room = jdbc.query("""
                SELECT live.team_id, live.meeting_id, live.friendship_id, live.account_id, live.session_id
                FROM native_screen_grants g JOIN active_meeting_media_peers live ON live.id = g.peer_id
                WHERE g.grant_hash = ? AND live.screen
                """, (rs, n) -> new Access(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getObject(3, UUID.class), rs.getObject(4, UUID.class), rs.getString(5)), digest).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
        lockRoom(room);
        var id = jdbc.query("""
                SELECT live.id FROM native_screen_grants g JOIN active_meeting_media_peers live ON live.id = g.peer_id
                WHERE g.grant_hash = ? AND live.screen AND live.room_key = ? AND live.session_id = ?
                """, (rs, n) -> rs.getObject(1, UUID.class), digest, room.roomKey(), room.session())
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        if (stop) {
            jdbc.update("DELETE FROM native_screen_grants WHERE peer_id = ?", id);
            jdbc.update("UPDATE meeting_media_peers SET screen = FALSE WHERE id = ?", id);
            return List.of();
        }
        jdbc.update("UPDATE meeting_media_peers SET expires_at = clock_timestamp() + interval '20 seconds' WHERE id = ?", id);
        return jdbc.queryForList("SELECT id FROM active_meeting_media_peers WHERE room_key = ? AND id <> ?",
                UUID.class, room.roomKey(), id);
    }

    @Transactional
    public void signal(Access a, UUID id, UUID recipient, String type, String sdp) {
        boolean offer = id.toString().compareTo(recipient.toString()) < 0;
        if (id.equals(recipient) || !(offer ? "offer" : "answer").equals(type)
                || sdp.isBlank() || sdp.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536 || sdp.indexOf(0) >= 0)
            throw new ApiFailure(VALIDATION_FAILED);
        lockRoom(a);
        own(a, id);
        int saved = jdbc.update("""
                INSERT INTO meeting_media_signals (sender, recipient, kind, sdp)
                SELECT ?, id, ?, ? FROM active_meeting_media_peers WHERE id = ? AND room_key = ?
                ON CONFLICT (sender, recipient) DO UPDATE SET sdp = EXCLUDED.sdp
                WHERE meeting_media_signals.sdp = EXCLUDED.sdp
                """, id, type, sdp, recipient, a.roomKey());
        if (saved == 0) throw new ApiFailure(NOT_FOUND);
    }

    @Transactional
    public void leave(Access a, UUID id) {
        jdbc.update("""
                DELETE FROM meeting_media_peers WHERE id IN (
                    SELECT id FROM active_meeting_media_peers
                    WHERE id = ? AND room_key = ? AND team_id IS NOT DISTINCT FROM ? AND account_id = ? AND session_id = ?)
                """, id, a.roomKey(), a.team(), a.account(), a.session());
    }

    @Scheduled(fixedDelay = 30000)
    public void expire() {
        jdbc.update("DELETE FROM meeting_media_peers WHERE expires_at < clock_timestamp()");
        jdbc.update("""
                DELETE FROM native_screen_grants g WHERE NOT EXISTS
                    (SELECT 1 FROM meeting_media_peers p WHERE p.id = g.peer_id AND p.screen)
                """);
    }
}
