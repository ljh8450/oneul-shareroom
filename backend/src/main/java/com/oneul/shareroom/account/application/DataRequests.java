package com.oneul.shareroom.account.application;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class DataRequests {
    private static final Duration EXPORT_LIFETIME = Duration.ofHours(24);
    private static final String REQUESTS = """
            SELECT d.*, r.revoked_at FROM data_requests d
            LEFT JOIN data_export_revocations r ON r.request_id = d.id
            WHERE d.account_id = ?
            """;
    private final JdbcTemplate jdbc;
    private final WriteRequests writes;
    private final Clock clock;

    DataRequests(JdbcTemplate jdbc, WriteRequests writes, Clock clock) {
        this.jdbc = jdbc;
        this.writes = writes;
        this.clock = clock;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Request create(UUID account, UUID key, Kind kind) {
        lockActive(account, true);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(account, "createDataRequest", key, kind.name(), id);
        if (previous.isPresent()) return get(account, previous.get());
        var blockers = kind == Kind.DELETE ? blockingTeams(account) : List.<Team>of();
        State state = kind == Kind.EXPORT ? State.READY : blockers.isEmpty() ? State.PENDING : State.BLOCKED;
        var now = clock.instant();
        jdbc.update("""
                INSERT INTO data_requests (id, account_id, kind, status, requested_at, updated_at, expires_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, account, kind.name(), state.name(), Timestamp.from(now), Timestamp.from(now),
                kind == Kind.EXPORT ? Timestamp.from(now.plus(EXPORT_LIFETIME)) : null);
        audit(id, state, now);
        return read(account, id, blockers);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public List<Request> list(UUID account) {
        var blockers = blockingTeams(account);
        return jdbc.query(REQUESTS + " ORDER BY d.requested_at DESC, d.id DESC LIMIT 50",
                (row, index) -> request(row, blockers), account);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Request get(UUID account, UUID id) {
        return read(account, id, blockingTeams(account));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Request confirm(UUID account, UUID id) {
        lockActive(account, true);
        var blockers = blockingTeams(account);
        var request = read(account, id, blockers);
        if (request.kind() != Kind.DELETE) throw new ApiFailure(NOT_FOUND);
        var now = clock.instant();
        if (!blockers.isEmpty()) {
            transition(id, State.BLOCKED, now);
            return read(account, id, blockers);
        }
        jdbc.query("SELECT erase_account_data(?, ?, ?)", (row, index) -> true, account, Timestamp.from(now), id);
        return read(account, id, blockers);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(UUID account, UUID id) {
        lockActive(account, true);
        var request = read(account, id, List.of());
        if (request.kind() != Kind.EXPORT) throw new ApiFailure(NOT_FOUND);
        var now = clock.instant();
        int added = jdbc.update("""
                INSERT INTO data_export_revocations (request_id, revoked_at) VALUES (?, ?)
                ON CONFLICT (request_id) DO NOTHING
                """, id, Timestamp.from(now));
        if (added != 0) audit(id, State.REVOKED, now);
    }

    public void requireReadyExport(UUID account, UUID requestId) {
        lockActive(account, false);
        var request = read(account, requestId, List.of());
        if (request.kind() != Kind.EXPORT || request.status() != State.READY) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    private void lockActive(UUID account, boolean exclusive) {
        if (jdbc.queryForList("""
                SELECT a.id FROM accounts a WHERE a.id = ? AND a.deleted_at IS NULL AND NOT EXISTS
                    (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id)
                """ + (exclusive ? " FOR UPDATE" : " FOR SHARE"), UUID.class, account).isEmpty()) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
    }

    private Request read(UUID owner, UUID id, List<Team> blockers) {
        return jdbc.query(REQUESTS + " AND d.id = ?", (row, index) -> request(row, blockers), owner, id)
                .stream().findFirst().orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Request request(ResultSet row, List<Team> blockers) throws SQLException {
        var kind = Kind.valueOf(row.getString("kind"));
        var state = State.valueOf(row.getString("status"));
        var expires = time(row, "expires_at");
        if (kind == Kind.EXPORT) {
            if (row.getTimestamp("revoked_at") != null) state = State.REVOKED;
            else if (!clock.instant().isBefore(expires)) state = State.EXPIRED;
        } else if (state != State.COMPLETED) {
            state = blockers.isEmpty() ? State.PENDING : State.BLOCKED;
        }
        return new Request(row.getObject("id", UUID.class), kind, state, time(row, "requested_at"),
                time(row, "updated_at"), expires, state == State.BLOCKED ? "LEADERSHIP_TRANSFER_REQUIRED" : null,
                state == State.BLOCKED ? blockers : List.of());
    }

    private List<Team> blockingTeams(UUID account) {
        return jdbc.query("""
                SELECT t.id, t.name FROM memberships m JOIN teams t ON t.id = m.team_id
                WHERE m.account_id = ? AND m.revoked_at IS NULL AND m.role = 'LEADER' ORDER BY t.name, t.id
                """, (row, index) -> new Team(row.getObject("id", UUID.class), row.getString("name")), account);
    }

    private void transition(UUID id, State state, Instant now) {
        if (jdbc.update("UPDATE data_requests SET status = ?, updated_at = ? WHERE id = ? AND status <> ?",
                state.name(), Timestamp.from(now), id, state.name()) != 0) audit(id, state, now);
    }

    private void audit(UUID id, State state, Instant now) {
        jdbc.update("INSERT INTO data_request_events (request_id, state, occurred_at) VALUES (?, ?, ?)",
                id, state.name(), Timestamp.from(now));
    }

    private static Instant time(ResultSet row, String column) throws SQLException {
        var value = row.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    public enum Kind { EXPORT, DELETE }
    public enum State { PENDING, READY, BLOCKED, COMPLETED, EXPIRED, REVOKED }
    public record Team(UUID teamId, String name) {}
    public record Request(UUID id, Kind kind, State status, Instant requestedAt, Instant updatedAt, Instant downloadExpiresAt, String reason,
            List<Team> blockingTeams) {}
}
