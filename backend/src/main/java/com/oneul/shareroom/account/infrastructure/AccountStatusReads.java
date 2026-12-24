package com.oneul.shareroom.account.infrastructure;

import java.sql.SQLException;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Requests may share a query only while its caller is acquiring a connection.
 * Close membership before issuing SQL. Never reuse a result for a later request.
 */
final class AccountStatusReads {
    private static final int LIMIT = 32;
    private static final String ACTIVE = """
            SELECT a.id FROM accounts a WHERE a.id = ANY (?) AND a.deleted_at IS NULL
            AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id)
            """;

    private static final class Group {
        final Set<UUID> ids = new HashSet<>();
        final CompletableFuture<Set<UUID>> result = new CompletableFuture<>();
        int requests;
    }

    private final JdbcTemplate db;
    private Group open;

    AccountStatusReads(JdbcTemplate db) {
        this.db = db;
    }

    boolean active(UUID actor) {
        // Never attach another caller to a transaction with a different view of the data,
        // or wait for another pool slot with a connection bound on this thread.
        if (TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.hasResource(db.getDataSource())) {
            return lookup(Set.of(actor)).contains(actor);
        }

        Group group;
        boolean first;
        synchronized (this) {
            first = open == null;
            if (first) open = new Group();
            group = open;
            group.ids.add(actor);
            if (++group.requests == LIMIT) open = null;
        }
        if (first) {
            try {
                Set<UUID> active = query(group);
                group.result.complete(active);
                return active.contains(actor);
            } catch (RuntimeException | Error failure) {
                close(group);
                group.result.completeExceptionally(failure);
                throw failure;
            }
        }
        try {
            return group.result.get(30, TimeUnit.SECONDS).contains(actor);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new DataAccessResourceFailureException("Interrupted checking account", interrupted);
        } catch (TimeoutException | ExecutionException failure) {
            throw new DataAccessResourceFailureException("Unable to check account", failure);
        }
    }

    private synchronized void close(Group group) {
        if (open == group) open = null;
    }

    private Set<UUID> lookup(Set<UUID> ids) {
        return db.execute((ConnectionCallback<Set<UUID>>) connection -> read(connection, ids));
    }

    private Set<UUID> query(Group group) {
        return db.execute((ConnectionCallback<Set<UUID>>) connection -> {
            close(group);
            return read(connection, group.ids);
        });
    }

    private Set<UUID> read(java.sql.Connection connection, Set<UUID> ids) throws SQLException {
        var result = new HashSet<UUID>();
        try (var query = connection.prepareStatement(ACTIVE)) {
            var values = connection.createArrayOf("uuid", ids.toArray());
            try {
                query.setArray(1, values);
                try (var rows = query.executeQuery()) {
                    while (rows.next()) result.add(rows.getObject(1, UUID.class));
                }
            } finally {
                values.free();
            }
        }
        return result;
    }
}
