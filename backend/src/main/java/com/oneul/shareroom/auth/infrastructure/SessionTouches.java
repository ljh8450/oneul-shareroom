package com.oneul.shareroom.auth.infrastructure;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;

/** Synchronous access-time-only writes. Join only while another request waits for a connection. */
final class SessionTouches {
    private static final int LIMIT = 32;
    private static final String UPDATE = """
            UPDATE spring_session
            SET last_access_time = t.ms, expiry_time = t.ms + 1000::bigint * max_inactive_interval
            FROM (SELECT ?::bigint AS ms) t
            WHERE session_id = ? AND creation_time = ? AND last_access_time < t.ms
              AND expiry_time > t.ms AND max_inactive_interval > 0
              AND NOT push_logout_started
              AND expiry_time > extract(epoch FROM clock_timestamp()) * 1000
            """;

    private record Touch(String id, long creation, long access) {
        void bind(PreparedStatement statement) throws SQLException {
            statement.setLong(1, access);
            statement.setString(2, id);
            statement.setLong(3, creation);
        }
    }

    private static final class Group {
        final ArrayList<Touch> times = new ArrayList<>();
        final CompletableFuture<Boolean> done = new CompletableFuture<>();
    }

    private final JdbcTemplate db;
    private Group pending;

    SessionTouches(JdbcTemplate db) {
        this.db = db;
    }

    void save(String id, long creation, long access) {
        var touch = new Touch(id, creation, access);
        Group group;
        boolean leader;
        synchronized (this) {
            leader = pending == null;
            if (leader) pending = new Group();
            group = pending;
            group.times.add(touch);
            if (group.times.size() == LIMIT) pending = null;
        }
        if (leader) {
            try {
                boolean saved = db.execute(UPDATE, (PreparedStatementCallback<Boolean>) statement -> {
                    close(group);
                    if (group.times.size() == 1) {
                        touch.bind(statement);
                        statement.executeUpdate();
                    } else {
                        // Consistent lock order across overlapping batches. Keep each
                        // timestamp, including valid earlier touches on the same session.
                        group.times.sort(Comparator.comparing(Touch::id).thenComparingLong(Touch::access));
                        for (var time : group.times) {
                            time.bind(statement);
                            statement.addBatch();
                        }
                        statement.setQueryTimeout(2);
                        try {
                            statement.executeBatch();
                        } catch (SQLException failure) {
                            // Isolate constraint violations and row waits. A connection
                            // or pool failure must not turn into 32 new requests.
                            String state = failure.getSQLState();
                            if (state != null && (state.startsWith("23") || state.equals("55P03")
                                    || state.equals("40P01") || state.equals("57014"))) return false;
                            throw failure;
                        }
                    }
                    return true;
                });
                group.done.complete(saved);
                if (saved) return;
            } catch (RuntimeException | Error failure) {
                close(group);
                // Do not pass another session's JDBC error details to followers.
                group.done.completeExceptionally(new DataAccessResourceFailureException("Session update failed"));
                throw failure;
            }
        } else {
            try {
                if (group.done.get(30, TimeUnit.SECONDS)) return;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new DataAccessResourceFailureException("Interrupted updating session", interrupted);
            } catch (ExecutionException | TimeoutException failed) {
                throw new DataAccessResourceFailureException("Unable to update session", failed);
            }
        }
        // One rejected row must not block unrelated sessions. A guarded replay
        // cannot undo a rotation, deletion, logout or a more recent access.
        db.execute(UPDATE, (PreparedStatementCallback<Void>) statement -> {
            statement.setQueryTimeout(3);
            touch.bind(statement);
            statement.executeUpdate();
            return null;
        });
    }

    private synchronized void close(Group group) {
        if (pending == group) pending = null;
    }
}
