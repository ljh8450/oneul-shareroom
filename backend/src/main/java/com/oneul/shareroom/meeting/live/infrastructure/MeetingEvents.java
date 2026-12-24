package com.oneul.shareroom.meeting.live.infrastructure;

import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteBudgets;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.team.application.TeamService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class MeetingEvents {
    private static final int BATCH_SIZE = 128;
    private static final int EVENT_LIMIT = 100;
    private static final long TIMEOUT_MILLIS = 30 * 60_000L;
    // Only a change detector. The roster trigger in V25 increments epoch even if the
    // exact same set of members rejoins. The viewer still reads their own consent over
    // the authenticated endpoint. Nothing from this expression is sent to a client.
    private static final String CONSENT_STAMP = """
            SELECT sha256(convert_to(jsonb_build_array(
                (SELECT epoch FROM ai_team_roster_epochs WHERE team_id = r.team_id),
                (SELECT jsonb_agg(jsonb_build_array(c.membership_id, c.policy_version,
                        c.allowed, extract(epoch FROM c.updated_at)) ORDER BY c.membership_id)
                 FROM recording_consents c WHERE c.meeting_id = r.id)
            )::text, 'UTF8'))
            FROM visible_team_meetings r
            """;
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MeetingEvents.class);
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
    private final Set<Room> scheduled = ConcurrentHashMap.newKeySet();
    // The only rejected tasks are late wakeups during shutdown.
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().daemon().name("meeting-events").factory(), new ThreadPoolExecutor.DiscardPolicy());
    private final ExecutorService writers = Executors.newVirtualThreadPerTaskExecutor();
    private final JdbcTemplate jdbc;
    private final TeamService teams;

    MeetingEvents(JdbcTemplate jdbc, TeamService teams) {
        this.jdbc = jdbc;
        this.teams = teams;
    }

    @PostConstruct
    void start() {
        // Other instances during a deploy, missed wakeups and sessions revoked in a quiet room.
        scheduler.scheduleWithFixedDelay(this::reconcile, 10, 10, TimeUnit.SECONDS);
        scheduler.scheduleWithFixedDelay(this::checkConsents, 1, 1, TimeUnit.SECONDS);
    }

    @PreDestroy
    @EventListener(ContextClosedEvent.class)
    void stop() {
        scheduler.shutdownNow();
        writers.shutdownNow();
        subscribers.forEach(this::close);
    }

    public void record(UUID teamId, UUID meetingId, Kind kind, UUID resourceId) {
        jdbc.update("""
                INSERT INTO meeting_events (team_id, meeting_id, kind, resource_id) VALUES (?, ?, ?, ?)
                """, teamId, meetingId, kind.name(), resourceId);
        var room = new Room(teamId, meetingId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { wake(room); }
            });
        } else {
            wake(room);
        }
    }

    public void endStage(UUID teamId, UUID meetingId, Timestamp time) {
        int changed = jdbc.update("""
                UPDATE presentation_states SET status = 'ENDED', version = version + 1, updated_at = ?
                WHERE team_id = ? AND meeting_id = ? AND status = 'LIVE'
                """, time, teamId, meetingId);
        if (changed == 1) record(teamId, meetingId, Kind.STAGE, meetingId);
    }

    public SseEmitter subscribe(UUID teamId, UUID meetingId, UUID actor, String sessionId, boolean watchConsent) {
        UUID membership = teams.requireMember(teamId, actor);
        var room = new Room(teamId, meetingId);
        var subscriber = jdbc.query("""
                SELECT m.joined_at,
                    (SELECT COALESCE(MAX(id), 0) FROM meeting_events WHERE meeting_id = r.id) AS cursor
                FROM memberships m JOIN visible_team_meetings r ON r.team_id = m.team_id
                WHERE m.id = ? AND r.id = ? AND m.revoked_at IS NULL
                """, (row, index) -> new Subscriber(room, actor, membership, row.getTimestamp("joined_at"),
                        sessionId, row.getLong("cursor"), newEmitter(), watchConsent), membership, meetingId)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        subscriber.emitter.onCompletion(() -> subscribers.remove(subscriber));
        subscriber.emitter.onTimeout(() -> close(subscriber));
        subscriber.emitter.onError(error -> subscribers.remove(subscriber));
        synchronized (subscribers) {
            if (subscribers.size() >= 256 ||
                    subscribers.stream().filter(s -> s.actor.equals(actor)).count() >= 4) {
                throw new WriteBudgets.Limited(30);
            }
            subscribers.add(subscriber);
        }
        wake(room);
        return subscriber.emitter;
    }

    SseEmitter newEmitter() {
        return new SseEmitter(TIMEOUT_MILLIS);
    }

    void reconcile() {
        subscribers.stream().map(s -> s.room).distinct().forEach(this::wake);
    }

    // One read for *all* occupied rooms, including commits made by another instance.
    // This scan can only request a refresh. Delivery requires another permission check
    // in the room snapshot, just like chat events, even for a slowly draining writer.
    void checkConsents() {
        if (subscribers.isEmpty()) return;
        var rooms = new LinkedHashMap<Room, byte[]>();
        for (var s : subscribers) {
            if (!s.watchConsent) continue;
            var current = s.consentStamp;
            var prior = rooms.put(s.room, current);
            if (current == null || (prior != null && !Arrays.equals(prior, current))) wake(s.room);
        }
        if (rooms.isEmpty()) return;
        try {
            // Hash the same ordered, fixed-width vector at each end. In a quiet room
            // no IDs or digests travel back. A missing room must force reauthorization.
            var summary = MessageDigest.getInstance("SHA-256");
            for (var digest : rooms.values()) if (digest != null) summary.update(digest);
            var packed = jdbc.query("""
                    SELECT CASE WHEN visible <> total THEN NULL
                                WHEN sha256(vector) = ? THEN ''::bytea ELSE vector END
                    FROM (
                        SELECT count(stamp.h) AS visible, count(*) AS total,
                               string_agg(stamp.h, ''::bytea ORDER BY watched.slot) AS vector
                        FROM unnest(?::uuid[]) WITH ORDINALITY AS watched(id,slot)
                        LEFT JOIN LATERAL (%s WHERE r.id = watched.id) AS stamp(h) ON true
                    ) states
                    """.formatted(CONSENT_STAMP), statement -> {
                statement.setBytes(1, summary.digest());
                statement.setArray(2, statement.getConnection().createArrayOf(
                        "uuid", rooms.keySet().stream().map(Room::meetingId).toArray()));
            }, (rows, index) -> rows.getBytes(1)).getFirst();
            if (packed == null) {
                rooms.keySet().forEach(this::wake);
            } else if (packed.length != 0) {
                if (packed.length != rooms.size() * 32) throw new IllegalStateException("Invalid consent vector");
                int offset = 0;
                for (var entry : rooms.entrySet()) {
                    if (!Arrays.equals(entry.getValue(), Arrays.copyOfRange(packed, offset, offset + 32)))
                        wake(entry.getKey());
                    offset += 32;
                }
            }
        } catch (RuntimeException | NoSuchAlgorithmException failed) {
            // Do not leave clients trusting a blind live connection. Reconnect via
            // the regular event stream and use HTTP while the monitor is unavailable.
            LOG.warn("Meeting consent check failed ({})", failed.getClass().getSimpleName());
            subscribers.stream().filter(s -> s.watchConsent).forEach(this::close);
        }
    }

    private void wake(Room room) {
        if (subscribers.isEmpty() || !scheduled.add(room)) return;
        scheduler.schedule(() -> {
            // Clear before taking a snapshot so a concurrent commit schedules another read.
            scheduled.remove(room);
            refresh(room);
        }, 20, TimeUnit.MILLISECONDS);
    }

    private void refresh(Room room) {
        var ready = new ArrayList<Subscriber>();
        for (var s : subscribers) {
            if (!s.room.equals(room)) continue;
            if (s.writing) s.missed = true;
            else ready.add(s);
        }
        for (int offset = 0; offset < ready.size(); offset += BATCH_SIZE) {
            var group = ready.subList(offset, Math.min(offset + BATCH_SIZE, ready.size()));
            try {
                var snapshot = snapshot(room, group);
                for (int i = 0; i < group.size(); i++) {
                    var s = group.get(i);
                    boolean allowed = snapshot.stamp != null && snapshot.permissions.charAt(i) == '1';
                    long now = System.currentTimeMillis();
                    if (allowed && s.nextHeartbeat > now && (!s.watchConsent ||
                            (s.nextConsent > now && Arrays.equals(snapshot.stamp, s.consentStamp)))
                            && (snapshot.events.isEmpty() || snapshot.events.getLast().id <= s.cursor)) continue;
                    s.writing = true;
                    writers.execute(() -> deliver(s, allowed, snapshot));
                }
                if (snapshot.events.size() == EVENT_LIMIT) wake(room);
            } catch (RuntimeException failed) {
                LOG.warn("Meeting event stream refresh failed ({})", failed.getClass().getSimpleName());
                group.forEach(this::close);
            }
        }
    }

    private Snapshot snapshot(Room room, List<Subscriber> group) {
        // One permission bit per subscription in input order, and just one copy of each event.
        // Both are read in the same statement, including in a quiet room (one null event).
        return jdbc.query("""
                WITH audience AS (
                    SELECT string_agg(CASE WHEN s.session_id IS NULL THEN '0' ELSE '1' END,
                                      '' ORDER BY v.slot) AS permissions
                    FROM unnest(?::uuid[], ?::uuid[], ?::timestamptz[], ?::text[])
                        WITH ORDINALITY AS v(member_id, actor, joined_at, session_id, slot)
                    LEFT JOIN memberships m ON m.id = v.member_id AND m.account_id = v.actor
                        AND m.team_id = ? AND m.revoked_at IS NULL AND m.joined_at = v.joined_at
                    LEFT JOIN accounts a ON a.id = m.account_id AND a.deleted_at IS NULL
                        AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id)
                    LEFT JOIN spring_session s ON s.session_id = v.session_id
                        AND s.principal_name = CAST(a.id AS text)
                        AND s.expiry_time > ? AND NOT s.push_logout_started
                        AND EXISTS (SELECT 1 FROM spring_session_attributes auth
                            WHERE auth.session_primary_id = s.primary_id AND auth.attribute_name = 'SPRING_SECURITY_CONTEXT')
                )
                SELECT CASE WHEN row_number() OVER (ORDER BY event.id) = 1 THEN permissions END,
                       event.id, event.kind, event.resource_id,
                       CASE WHEN row_number() OVER (ORDER BY event.id) = 1
                            THEN (%s WHERE r.id = ? AND r.team_id = ?) END AS stamp
                FROM audience
                LEFT JOIN LATERAL (
                    SELECT id, kind, resource_id FROM meeting_events
                    WHERE team_id = ? AND meeting_id = ? AND id > ? ORDER BY id LIMIT ?
                ) event ON true
                ORDER BY event.id
                """.formatted(CONSENT_STAMP), statement -> {
            var db = statement.getConnection();
            statement.setArray(1, db.createArrayOf("uuid", group.stream().map(s -> s.membership).toArray()));
            statement.setArray(2, db.createArrayOf("uuid", group.stream().map(s -> s.actor).toArray()));
            statement.setArray(3, db.createArrayOf("timestamptz", group.stream()
                    .map(s -> s.joinedAt.toInstant().toString()).toArray()));
            statement.setArray(4, db.createArrayOf("text", group.stream().map(s -> s.sessionId).toArray()));
            statement.setObject(5, room.teamId);
            statement.setLong(6, System.currentTimeMillis());
            statement.setObject(7, room.meetingId);
            statement.setObject(8, room.teamId);
            statement.setObject(9, room.teamId);
            statement.setObject(10, room.meetingId);
            statement.setLong(11, group.stream().mapToLong(s -> s.cursor).min().orElseThrow());
            statement.setInt(12, EVENT_LIMIT);
        }, rows -> {
            if (!rows.next()) throw new IllegalStateException("Missing meeting audience");
            String permissions = rows.getString(1);
            byte[] stamp = rows.getBytes("stamp");
            if (permissions.length() != group.size()) throw new IllegalStateException("Invalid meeting audience");
            var events = new ArrayList<Event>();
            do {
                if (rows.getString("kind") != null) events.add(new Event(rows.getLong("id"),
                        rows.getString("kind"), rows.getObject("resource_id", UUID.class)));
            } while (rows.next());
            return new Snapshot(permissions, events, stamp);
        });
    }

    // Never block the JDBC scheduler or queue a second authorized batch behind a slow client.
    private void deliver(Subscriber s, boolean allowed, Snapshot snapshot) {
        try {
            if (!subscribers.contains(s)) return;
            if (!allowed) {
                s.emitter.send(SseEmitter.event().name("access-ended").data("권한을 다시 확인해 주세요."));
                close(s);
                return;
            }
            if (s.nextHeartbeat == 0) s.emitter.send(SseEmitter.event().name("ready").data("connected"));
            boolean changed = !Arrays.equals(s.consentStamp, snapshot.stamp);
            if (s.watchConsent && (changed || s.nextConsent <= System.currentTimeMillis())) {
                s.emitter.send(SseEmitter.event().name("consent").data(changed ? "check" : "alive"));
                s.consentStamp = snapshot.stamp;
                // Quiet rooms reconcile every ten seconds. Limit additional heartbeat
                // frames in busy rooms, leaving slack for a client-side 15s watchdog.
                s.nextConsent = System.currentTimeMillis() + 2500;
            }
            for (Event event : snapshot.events) {
                if (event.id <= s.cursor) continue;
                if (!subscribers.contains(s)) return;
                s.emitter.send(SseEmitter.event().id(Long.toString(event.id)).name("change").data(event));
                s.cursor = event.id;
                if (s.missed) break; // Recheck access before draining a stalled writer's remaining events.
            }
            long time = System.currentTimeMillis();
            if (time >= s.nextHeartbeat) {
                s.emitter.send(SseEmitter.event().comment("heartbeat"));
                s.nextHeartbeat = time + 20_000;
            }
        } catch (IOException | RuntimeException rejected) {
            close(s);
        } finally {
            scheduler.execute(() -> {
                s.writing = false;
                if (s.missed && subscribers.contains(s)) wake(s.room);
                s.missed = false;
            });
        }
    }

    private void close(Subscriber subscriber) {
        if (subscribers.remove(subscriber)) subscriber.emitter.complete();
    }

    public enum Kind { STAGE, FEEDBACK, CHAT, TRANSFER, DRAFT }
    private record Room(UUID teamId, UUID meetingId) {}
    private record Event(long id, String kind, UUID resourceId) {}
    private record Snapshot(String permissions, List<Event> events, byte[] stamp) {}

    private static final class Subscriber {
        final SseEmitter emitter;
        final Room room;
        final UUID actor;
        final UUID membership;
        final Timestamp joinedAt;
        final String sessionId;
        final boolean watchConsent;
        long cursor;
        long nextHeartbeat;
        long nextConsent;
        volatile byte[] consentStamp;
        boolean writing;
        volatile boolean missed;

        Subscriber(Room room, UUID actor, UUID membership, Timestamp joinedAt,
                String sessionId, long cursor, SseEmitter emitter, boolean watchConsent) {
            this.room = room;
            this.actor = actor;
            this.membership = membership;
            this.joinedAt = joinedAt;
            this.sessionId = sessionId;
            this.watchConsent = watchConsent;
            this.cursor = cursor;
            this.emitter = emitter;
        }
    }
}
