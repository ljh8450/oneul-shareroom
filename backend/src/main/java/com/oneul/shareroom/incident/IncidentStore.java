package com.oneul.shareroom.incident;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.oneul.shareroom.api.ApiFailure.Reason.INCIDENT_STATE_CONFLICT;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.incident.IncidentData.*;

@Repository
public class IncidentStore {
    private static final Classification HEALTH = new Classification(Kind.UNAVAILABLE, Component.WEB, Impact.SERVICE_WIDE);
    private static final Classification PUSH = new Classification(Kind.DELIVERY_DELAY, Component.PUSH, Impact.PARTIAL);
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Clock clock;

    IncidentStore(JdbcTemplate jdbc, PlatformTransactionManager transactions, Clock clock) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(transactions);
        this.clock = clock;
    }

    public View forTicket(UUID ticketId) {
        return jdbc.query("""
                SELECT i.* FROM incident_ticket_links link JOIN incidents i ON i.id = link.incident_id WHERE link.ticket_id = ?
                """, this::read, ticketId).stream().findFirst().orElse(null);
    }

    // The application locks and authorizes the support ticket before this call.
    public View promote(Environment environment, UUID ticketId, UUID actor, Classification classification) {
        return tx.execute(status -> {
            var previous = forTicket(ticketId);
            if (previous != null) return previous;
            var time = clock.instant();
            UUID incident = open(environment, classification, time);
            jdbc.update("INSERT INTO incident_ticket_links (ticket_id, incident_id) VALUES (?, ?)", ticketId, incident);
            action(incident, actor, "TICKET_PROMOTED", time, null);
            return get(incident);
        });
    }

    void observe(Environment environment, Observation observation) {
        tx.executeWithoutResult(status -> observe(environment, HEALTH, observation));
    }

    private void observe(Environment environment, Classification type, Observation observation) {
        lockFingerprint(environment, type);
        var previous = jdbc.queryForList("""
                SELECT e.incident_id FROM incident_monitor_events e JOIN incidents i ON i.id = e.incident_id
                WHERE e.episode_id = ? AND i.environment = ?
                """, UUID.class, observation.episodeId(), environment.name()).stream().findFirst();
        if (observation.recovered()) {
            if (previous.isPresent()) recoverMonitor(previous.get(), observation);
            return;
        }
        if (previous.isPresent()) return;
        UUID incident = open(environment, type, observation.at());
        jdbc.update("INSERT INTO incident_monitor_events (episode_id, incident_id) VALUES (?, ?)",
                observation.episodeId(), incident);
        action(incident, null, "MONITOR_DETECTED", observation.at(), null);
    }

    boolean deliveryAlertResolutionPending(Environment environment, Instant started) {
        Instant timestamp = started.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        return readDeliveryAlert(environment).map(previous -> timestamp.isAfter(previous.started())
                || timestamp.equals(previous.started()) && previous.activeEpisode() != null).orElse(true);
    }

    void observeDeliveryAlert(Environment environment, Instant started, boolean resolved, Instant received) {
        // PostgreSQL stores microseconds. Normalize before comparing a redelivery to its stored watermark.
        Instant timestamp = started.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        tx.executeWithoutResult(status -> {
            lockFingerprint(environment, PUSH);
            var previous = readDeliveryAlert(environment).orElse(null);
            if (previous != null && (timestamp.isBefore(previous.started())
                    || timestamp.equals(previous.started()) && (!resolved || previous.activeEpisode() == null))) return;

            UUID episode = previous == null ? null : previous.activeEpisode();
            if (episode == null) {
                episode = UUID.randomUUID();
                // A resolved webhook can be the only receipt for a brief outage.
                observe(environment, PUSH, new Observation(episode, timestamp, false));
            }
            if (resolved) observe(environment, PUSH, new Observation(episode, received, true));
            jdbc.update("""
                    INSERT INTO incident_delivery_alerts(environment, starts_at, episode_id) VALUES (?, ?, ?)
                    ON CONFLICT (environment) DO UPDATE SET starts_at=EXCLUDED.starts_at, episode_id=EXCLUDED.episode_id
                    """, environment.name(), at(timestamp), resolved ? null : episode);
        });
    }

    private Optional<DeliveryAlert> readDeliveryAlert(Environment environment) {
        return jdbc.query("""
                SELECT starts_at, episode_id FROM incident_delivery_alerts WHERE environment = ?
                """, (row, n) -> new DeliveryAlert(row.getTimestamp(1).toInstant(), row.getObject(2, UUID.class)),
                environment.name()).stream().findFirst();
    }

    private record DeliveryAlert(Instant started, UUID activeEpisode) {}

    private void recoverMonitor(UUID incident, Observation observation) {
        jdbc.queryForObject("SELECT id FROM incidents WHERE id = ? FOR UPDATE", UUID.class, incident);
        if (jdbc.update("UPDATE incident_monitor_events SET recovered_at = ? WHERE episode_id = ? AND recovered_at IS NULL",
                at(observation.at()), observation.episodeId()) == 0) return;
        action(incident, null, "MONITOR_RECOVERED", observation.at(), null);
        if (!hasActiveMonitor(incident)) markRecovered(incident, null, observation.at());
    }

    public void recordMeetingFailure(Environment environment, UUID request, UUID owner, Instant failed) {
        var type = new Classification(Kind.REQUEST_FAILURE, Component.MEETING, Impact.PARTIAL);
        tx.executeWithoutResult(status -> {
            if (jdbc.queryForList("SELECT id FROM accounts WHERE id=? FOR KEY SHARE", UUID.class, owner).isEmpty()) return;
            lockFingerprint(environment, type);
            if (!jdbc.queryForList("SELECT request_id FROM meeting_failure_references WHERE request_id=?",
                    UUID.class, request).isEmpty()) return;
            // Recovery closes an episode for this fingerprint. Receipts can arrive out of order across instances.
            UUID incident = jdbc.queryForList("""
                    SELECT id FROM incidents WHERE environment=? AND kind=? AND component=? AND recovered_at >= ?
                    ORDER BY recovered_at, detected_at, id LIMIT 1
                    """, UUID.class, environment.name(), type.kind().name(), type.component().name(), at(failed))
                    .stream().findFirst().orElseGet(() -> open(environment, type, failed));
            jdbc.update("UPDATE incidents SET detected_at=? WHERE id=? AND detected_at>?", at(failed), incident, at(failed));
            jdbc.update("INSERT INTO meeting_failure_references VALUES(?,?,?,?)", request, owner, incident, at(failed));
        });
    }

    public UUID incidentForReference(UUID request) {
        return jdbc.queryForList("SELECT incident_id FROM meeting_failure_references WHERE request_id=?", UUID.class, request)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public record RequestStatus(UUID requestId, boolean recovered) {}

    public RequestStatus meetingFailureStatus(UUID request, UUID actor) {
        return jdbc.query("""
                SELECT i.recovered_at IS NOT NULL FROM meeting_failure_references f
                JOIN incidents i ON i.id=f.incident_id WHERE f.request_id=? AND f.owner_id=?
                """, (r,n) -> new RequestStatus(request, r.getBoolean(1)), request, actor)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private UUID open(Environment environment, Classification classification, Instant detected) {
        lockFingerprint(environment, classification);
        var previous = jdbc.queryForList("""
                SELECT id FROM incidents WHERE environment = ? AND kind = ? AND component = ? AND recovered_at IS NULL
                """, UUID.class, environment.name(), classification.kind().name(), classification.component().name())
                .stream().findFirst();
        if (previous.isPresent()) return previous.get();
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO incidents (id, environment, kind, component, impact, detected_at, ready_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, environment.name(), classification.kind().name(), classification.component().name(),
                classification.impact().name(), at(detected), at(clock.instant()));
        return id;
    }

    private void lockFingerprint(Environment environment, Classification classification) {
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", row -> {},
                "incident/" + environment + "/" + classification.kind() + "/" + classification.component());
    }

    public View recover(UUID id, UUID actor) {
        return tx.execute(status -> {
            var incident = get(id);
            lockFingerprint(incident.environment(), new Classification(incident.kind(), incident.component(), incident.impact()));
            if (hasActiveMonitor(id)) throw new ApiFailure(INCIDENT_STATE_CONFLICT);
            markRecovered(id, actor, clock.instant());
            return get(id);
        });
    }

    private boolean hasActiveMonitor(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM incident_monitor_events WHERE incident_id = ? AND recovered_at IS NULL)
                """, Boolean.class, id));
    }

    private void markRecovered(UUID id, UUID actor, Instant time) {
        if (jdbc.update("UPDATE incidents SET recovered_at = GREATEST(detected_at, ?) WHERE id = ? AND recovered_at IS NULL",
                at(time), id) != 0) action(id, actor, "RECOVERY_CONFIRMED", time, null);
    }

    public View recheckOrRetry(UUID id, UUID actor) {
        return tx.execute(status -> {
            var time = clock.instant();
            var rows = jdbc.queryForList("""
                    UPDATE incidents SET github_state = CASE github_state WHEN 'MANUAL' THEN 'CHECK' ELSE 'READY' END,
                        ready_at = ?
                    WHERE id = ? AND github_state IN ('BLOCKED', 'MANUAL') RETURNING github_state
                    """, String.class, at(time), id);
            if (rows.isEmpty()) {
                get(id);
                throw new ApiFailure(INCIDENT_STATE_CONFLICT);
            }
            action(id, actor, rows.getFirst().equals("CHECK") ? "RECONCILIATION_REQUESTED" : "RETRY_REQUESTED", time, null);
            return get(id);
        });
    }

    Optional<Claim> claim(Environment environment) {
        return tx.execute(status -> {
            Instant now = clock.instant();
            var name = environment.name();
            // Only the initial gate is unrestricted. PostgreSQL rounds TIMESTAMPTZ to microseconds,
            // so writing raw nanoseconds could make our own gate appear later than this first poll.
            jdbc.update("INSERT INTO incident_relay_gate VALUES (?, ?) ON CONFLICT DO NOTHING",
                    name, at(now.truncatedTo(java.time.temporal.ChronoUnit.MICROS)));
            Timestamp available = jdbc.queryForObject("SELECT not_before FROM incident_relay_gate WHERE environment = ? FOR UPDATE",
                    Timestamp.class, name);
            if (available != null && available.toInstant().isAfter(now)) return Optional.empty();
            var expired = jdbc.queryForList("""
                    UPDATE incidents SET github_state = 'CHECK', claim_token = NULL, lease_until = NULL, ready_at = ?,
                        error_code = 'LEASE_EXPIRED'
                    WHERE environment = ? AND github_state IN ('CREATING', 'CHECKING') AND lease_until <= ?
                    RETURNING id
                    """, UUID.class, at(now), name, at(now));
            expired.forEach(id -> action(id, null, "LEASE_EXPIRED", now, "LEASE_EXPIRED"));
            if (Boolean.TRUE.equals(jdbc.queryForObject("""
                    SELECT EXISTS (SELECT 1 FROM incidents WHERE environment = ? AND github_state IN ('CREATING','CHECKING'))
                    """, Boolean.class, name))) return Optional.empty();

            UUID token = UUID.randomUUID();
            var pending = jdbc.query("""
                    UPDATE incidents SET github_state = CASE github_state WHEN 'READY' THEN 'CREATING' ELSE 'CHECKING' END,
                        attempt_count = attempt_count + CASE WHEN github_state = 'READY' THEN 1 ELSE 0 END,
                        check_count = check_count + CASE WHEN github_state = 'CHECK' THEN 1 ELSE 0 END,
                        first_attempt_at = CASE WHEN github_state = 'READY' THEN ? ELSE first_attempt_at END,
                        claim_token = ?, lease_until = ?
                    WHERE id = (SELECT id FROM incidents WHERE environment = ? AND github_state IN ('READY', 'CHECK')
                        AND ready_at <= ? ORDER BY ready_at, id LIMIT 1 FOR UPDATE SKIP LOCKED)
                    RETURNING *
                    """, (row, index) -> new Claim(read(row, index), token, time(row.getTimestamp("first_attempt_at")),
                    row.getInt("check_count")), at(now), token, at(now.plusSeconds(90)), name, at(now)).stream().findFirst();
            pending.ifPresent(claim -> action(claim.incident().id(), null,
                    claim.reconciling() ? "RECONCILIATION_STARTED" : "ISSUE_REQUEST_STARTED", now, null));
            return pending;
        });
    }

    void finish(Claim claim, State state, String error, Instant when, GitHubIssues.Link link, Instant limitUntil) {
        tx.executeWithoutResult(status -> {
            var current = claim.incident();
            var now = clock.instant();
            if (limitUntil != null) jdbc.update("""
                    UPDATE incident_relay_gate SET not_before = GREATEST(not_before, ?) WHERE environment = ?
                    """, at(limitUntil), current.environment().name());
            if (jdbc.update("""
                    UPDATE incidents SET github_state = ?, error_code = ?, ready_at = ?, claim_token = NULL, lease_until = NULL,
                        github_number = ?, github_url = ? WHERE id = ? AND claim_token = ?
                    """, state.name(), error, at(when), link == null ? null : link.number(), link == null ? null : link.url(),
                    current.id(), claim.token()) == 1) action(current.id(), null, state.name(), now, error);
        });
    }

    public View get(UUID id) {
        return jdbc.query("SELECT * FROM incidents WHERE id = ?", this::read, id).stream().findFirst()
                .orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    public List<View> list(Timestamp before, UUID beforeId, int limit) {
        return jdbc.query("""
                SELECT * FROM incidents WHERE (detected_at, id) < (?, ?)
                ORDER BY detected_at DESC, id DESC LIMIT ?
                """, this::read, before, beforeId, limit);
    }

    public List<Action> history(UUID id) {
        return jdbc.query("""
                SELECT action, occurred_at, error_code FROM incident_actions WHERE incident_id = ? ORDER BY id DESC LIMIT 100
                """, (row, index) -> new Action(row.getString("action"), row.getTimestamp("occurred_at").toInstant(),
                row.getString("error_code")), id);
    }

    private void action(UUID id, UUID actor, String action, Instant now, String error) {
        jdbc.update("INSERT INTO incident_actions (incident_id, actor_id, action, occurred_at, error_code) VALUES (?, ?, ?, ?, ?)",
                id, actor, action, at(now), error);
    }

    private View read(ResultSet row, int index) throws SQLException {
        return new View(row.getObject("id", UUID.class), Environment.valueOf(row.getString("environment")),
                Kind.valueOf(row.getString("kind")), Component.valueOf(row.getString("component")),
                Impact.valueOf(row.getString("impact")), row.getTimestamp("detected_at").toInstant(),
                time(row.getTimestamp("recovered_at")), State.valueOf(row.getString("github_state")), row.getInt("attempt_count"),
                row.getObject("github_number", Long.class), row.getString("github_url"), row.getString("error_code"));
    }

    private static Timestamp at(Instant instant) { return Timestamp.from(instant); }
    private static Instant time(Timestamp timestamp) { return timestamp == null ? null : timestamp.toInstant(); }
}
