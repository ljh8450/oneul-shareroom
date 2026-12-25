package com.oneul.shareroom.api;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

import org.springframework.jdbc.core.ColumnMapRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.PreparedStatementCallback;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.RowMapperResultSetExtractor;

/**
 * A request-local SELECT, its bindings and decoder. Keep the same query for the
 * individual endpoint and the PostgreSQL multi-result read. Never cache a read.
 */
public final class PreparedRead<T> {
    private final String sql;
    private final ResultSetExtractor<T> decoder;
    private final Object[] parameters;
    private T value;
    private boolean decoded;

    public PreparedRead(String sql, ResultSetExtractor<T> decoder, Object... parameters) {
        this.sql = sql;
        this.decoder = decoder;
        this.parameters = parameters;
    }

    public static <E> PreparedRead<List<E>> rows(String sql, RowMapper<E> mapper, Object... parameters) {
        return new PreparedRead<>(sql, new RowMapperResultSetExtractor<>(mapper), parameters);
    }

    public static PreparedRead<List<Map<String, Object>>> maps(String sql, Object... parameters) {
        return rows(sql, new ColumnMapRowMapper(), parameters);
    }

    public <R> PreparedRead<R> map(Function<T, R> transform) {
        return new PreparedRead<>(sql, rows -> transform.apply(decoder.extractData(rows)), parameters);
    }

    public T read(JdbcTemplate jdbc) {
        return jdbc.query(sql, decoder, parameters);
    }

    public T result() {
        if (!decoded) throw new IllegalStateException("Read has not completed");
        return value;
    }

    private void accept(ResultSet rows) throws SQLException {
        value = decoder.extractData(rows);
        decoded = true;
    }

    // Start the caller's fresh transaction with a local snapshot, without changing
    // the session isolation of a pooled connection before and after every read.
    public static void snapshot(JdbcTemplate jdbc, PreparedRead<?>... queries) {
        String sql = "SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY;\n"
                + Arrays.stream(queries).map(q -> q.sql).collect(Collectors.joining(";\n"));
        jdbc.execute(sql, (PreparedStatementCallback<Void>) statement -> {
            if (statement.getConnection().getAutoCommit()) throw new SQLException("Missing transaction");
            int index = 1;
            for (var query : queries) {
                for (Object parameter : query.parameters) statement.setObject(index++, parameter);
            }
            if (statement.execute() || statement.getUpdateCount() != 0)
                throw new SQLException("Expected transaction settings");
            boolean hasRows = statement.getMoreResults();
            for (var query : queries) {
                if (!hasRows) throw new SQLException("Expected a query result");
                try (var rows = statement.getResultSet()) {
                    query.accept(rows);
                }
                hasRows = statement.getMoreResults();
            }
            if (hasRows || statement.getUpdateCount() != -1) throw new SQLException("Unexpected query result");
            return null;
        });
    }
}
