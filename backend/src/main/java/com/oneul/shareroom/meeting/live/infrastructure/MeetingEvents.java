package com.oneul.shareroom.meeting.live.infrastructure;

import java.io.IOException;
import java.sql.Timestamp;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.Meeting;
import com.oneul.shareroom.team.application.TeamService;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class MeetingEvents {
    private static final long POLL_MILLIS = 750;
    private static final long TIMEOUT_MILLIS = 120_000;
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(MeetingEvents.class);
    private final Set<Subscriber> subscribers = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("meeting-events").factory());
    private final JdbcTemplate jdbc;
    private final TeamService teams;

    MeetingEvents(JdbcTemplate jdbc, TeamService teams) {
        this.jdbc = jdbc;
        this.teams = teams;
    }

    @PostConstruct
    void start() {
        scheduler.scheduleWithFixedDelay(this::poll, POLL_MILLIS, POLL_MILLIS, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    @EventListener(ContextClosedEvent.class)
    void stop() {
        scheduler.shutdownNow();
        subscribers.forEach(this::close);
    }

    public void record(UUID teamId, UUID meetingId, Kind kind, UUID resourceId) {
        jdbc.update("""
                INSERT INTO meeting_events (team_id, meeting_id, kind, resource_id) VALUES (?, ?, ?, ?)
                """, teamId, meetingId, kind.name(), resourceId);
    }

    public void endStage(UUID teamId, UUID meetingId, Timestamp time) {
        int changed = jdbc.update("""
                UPDATE presentation_states SET status = 'ENDED', version = version + 1, updated_at = ?
                WHERE team_id = ? AND meeting_id = ? AND status = 'LIVE'
                """, time, teamId, meetingId);
        if (changed == 1) record(teamId, meetingId, Kind.STAGE, meetingId);
    }

    public SseEmitter subscribe(UUID teamId, UUID meetingId, UUID actor, String sessionId) {
        UUID membership = teams.requireMember(teamId, actor);
        var joined = jdbc.queryForList("""
                SELECT m.joined_at FROM memberships m JOIN visible_team_meetings r ON r.team_id = m.team_id
                WHERE m.id = ? AND r.id = ? AND m.revoked_at IS NULL
                """, Timestamp.class, membership, meetingId).stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
        long cursor = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM meeting_events WHERE meeting_id = ?",
                Long.class, meetingId);
        var subscriber = new Subscriber(teamId, meetingId, actor, membership, joined, sessionId, cursor);
        subscriber.emitter.onCompletion(() -> subscribers.remove(subscriber));
        subscriber.emitter.onTimeout(() -> close(subscriber));
        subscriber.emitter.onError(error -> subscribers.remove(subscriber));
        subscribers.add(subscriber);
        return subscriber.emitter;
    }

    private void poll() {
        for (var subscriber : subscribers) {
            try {
                poll(subscriber);
            } catch (IOException rejected) {
                close(subscriber);
            } catch (RuntimeException failed) {
                LOG.warn("Meeting event stream refresh failed ({})", failed.getClass().getSimpleName());
                close(subscriber);
            }
        }
    }

    private void poll(Subscriber s) throws IOException {
        // The sentinel row distinguishes an authorized quiet room from an expired grant in the same snapshot.
        List<Event> rows = jdbc.query("""
                SELECT event.id, event.kind, event.resource_id
                FROM memberships m JOIN spring_session sesh
                    ON sesh.session_id = ? AND sesh.principal_name = CAST(m.account_id AS text)
                    AND sesh.expiry_time > ?
                LEFT JOIN LATERAL (
                    SELECT id, kind, resource_id FROM meeting_events
                    WHERE team_id = m.team_id AND meeting_id = ? AND id > ? ORDER BY id LIMIT 100
                ) event ON true
                WHERE m.team_id = ? AND m.id = ? AND m.account_id = ? AND m.revoked_at IS NULL AND m.joined_at = ?
                ORDER BY event.id
                """, (row, index) -> new Event(row.getLong("id"), row.getString("kind"),
                row.getObject("resource_id", UUID.class)), s.sessionId, System.currentTimeMillis(), s.meetingId,
                s.cursor, s.teamId, s.membership, s.actor, s.joinedAt);
        if (rows.isEmpty()) {
            s.emitter.send(SseEmitter.event().name("access-ended").data("권한을 다시 확인해 주세요."));
            close(s);
            return;
        }
        if (s.nextHeartbeat == 0) s.emitter.send(SseEmitter.event().name("ready").data("connected"));
        for (Event event : rows) {
            if (event.kind() == null) continue;
            s.emitter.send(SseEmitter.event().id(Long.toString(event.id())).name("change").data(event));
            s.cursor = event.id();
        }
        long time = System.currentTimeMillis();
        if (time >= s.nextHeartbeat) {
            s.emitter.send(SseEmitter.event().comment("heartbeat"));
            s.nextHeartbeat = time + 15_000;
        }
    }

    private void close(Subscriber subscriber) {
        if (subscribers.remove(subscriber)) subscriber.emitter.complete();
    }

    public enum Kind { STAGE, FEEDBACK, CHAT, TRANSFER, DRAFT }
    private record Event(long id, String kind, UUID resourceId) {}

    private static final class Subscriber {
        final SseEmitter emitter = new SseEmitter(TIMEOUT_MILLIS);
        final UUID teamId;
        final UUID meetingId;
        final UUID actor;
        final UUID membership;
        final Timestamp joinedAt;
        final String sessionId;
        long cursor;
        long nextHeartbeat;

        Subscriber(UUID teamId, UUID meetingId, UUID actor, UUID membership, Timestamp joinedAt,
                String sessionId, long cursor) {
            this.teamId = teamId;
            this.meetingId = meetingId;
            this.actor = actor;
            this.membership = membership;
            this.joinedAt = joinedAt;
            this.sessionId = sessionId;
            this.cursor = cursor;
        }
    }
}
