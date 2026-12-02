package com.oneul.shareroom.api;

import java.security.MessageDigest;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.oneul.shareroom.api.ApiFailure.Reason.IDEMPOTENCY_KEY_REUSED;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Component
public class WriteRequests {
    private final JdbcTemplate jdbc;

    WriteRequests(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    // The caller stores the returned resource in the same transaction as a new claim.
    public Optional<UUID> claimSingle(UUID actor, String operation, UUID key, String request, UUID newId) {
        byte[] hash = sha256(request);
        int claimed = jdbc.update("""
                INSERT INTO write_requests (actor_id, operation, request_key, request_hash, result_resource_ids)
                VALUES (?, ?, ?, ?, jsonb_build_array(CAST(? AS uuid)))
                ON CONFLICT (actor_id, operation, request_key) DO NOTHING
                """, actor, operation, key, hash, newId);
        if (claimed == 1) {
            return Optional.empty();
        }

        // At READ COMMITTED, the next statement sees the committed conflicting claim.
        var previous = jdbc.queryForObject("""
                SELECT request_hash, CAST(result_resource_ids ->> 0 AS uuid) AS result_id
                FROM write_requests WHERE actor_id = ? AND operation = ? AND request_key = ?
                """, (row, index) -> new StoredResult(row.getBytes("request_hash"),
                row.getObject("result_id", UUID.class)), actor, operation, key);
        if (!MessageDigest.isEqual(previous.hash(), hash)) {
            throw new ApiFailure(IDEMPOTENCY_KEY_REUSED);
        }
        return Optional.of(previous.id());
    }

    private record StoredResult(byte[] hash, UUID id) {
    }
}
