package com.oneul.shareroom.api;

import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.IDEMPOTENCY_KEY_REUSED;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Component
public class WriteRequests {
    private static final TypeReference<List<UUID>> RESULT_IDS = new TypeReference<>() {};
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;

    WriteRequests(JdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    public Optional<UUID> claimSingle(UUID actor, String operation, UUID key, String request, UUID newId) {
        return claim(actor, operation, key, request, List.of(newId)).map(List::getFirst);
    }

    // The caller saves the result resources in the same transaction as the claim.
    public Optional<List<UUID>> claim(UUID actor, String operation, UUID key, String request, List<UUID> newIds) {
        byte[] hash = sha256(request);
        int claimed = jdbc.update("""
                INSERT INTO write_requests (actor_id, operation, request_key, request_hash, result_resource_ids)
                VALUES (?, ?, ?, ?, CAST(? AS jsonb))
                ON CONFLICT (actor_id, operation, request_key) DO NOTHING
                """, actor, operation, key, hash, json.writeValueAsString(newIds));
        if (claimed == 1) {
            return Optional.empty();
        }

        // At READ COMMITTED, the next statement sees the committed conflicting claim.
        var previous = jdbc.queryForObject("""
                SELECT request_hash, result_resource_ids
                FROM write_requests WHERE actor_id = ? AND operation = ? AND request_key = ?
                """, (row, index) -> new StoredResult(row.getBytes("request_hash"),
                row.getString("result_resource_ids")), actor, operation, key);
        if (!MessageDigest.isEqual(previous.hash(), hash)) {
            throw new ApiFailure(IDEMPOTENCY_KEY_REUSED);
        }
        return Optional.of(json.readValue(previous.ids(), RESULT_IDS));
    }

    private record StoredResult(byte[] hash, String ids) {
    }
}
