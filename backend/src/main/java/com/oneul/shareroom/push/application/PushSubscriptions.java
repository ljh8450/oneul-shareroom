package com.oneul.shareroom.push.application;

import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.domain.SubscriptionInput;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.PUSH_ENDPOINT_CONFLICT;

@Service
public class PushSubscriptions {
    private final JdbcTemplate jdbc;
    private final MeetingReminders reminders;

    PushSubscriptions(JdbcTemplate jdbc, MeetingReminders reminders) {
        this.jdbc = jdbc;
        this.reminders = reminders;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Registration register(UUID accountId, String sessionId, SubscriptionInput write) {
        // Serialize writes with logout even when both requests already passed Spring Security.
        var sessions = jdbc.queryForList("""
                SELECT CAST(primary_id AS uuid) FROM spring_session
                WHERE session_id = ? AND principal_name = ? AND NOT push_logout_started FOR UPDATE
                """, UUID.class, sessionId, accountId.toString());
        if (sessions.isEmpty()) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        reminders.lockAccount(accountId);
        UUID registrationSession = sessions.getFirst();
        UUID newId = UUID.randomUUID();
        var ids = jdbc.query(connection -> {
            var statement = connection.prepareStatement("""
                    INSERT INTO push_subscriptions (id, account_id, endpoint, endpoint_digest, p256dh, auth,
                                                    registered_session_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (endpoint_digest) DO UPDATE
                    SET p256dh = EXCLUDED.p256dh, auth = EXCLUDED.auth, revoked_at = NULL,
                        registered_session_id = EXCLUDED.registered_session_id,
                        updated_at = GREATEST(clock_timestamp(), push_subscriptions.updated_at + INTERVAL '1 microsecond')
                    WHERE push_subscriptions.account_id = EXCLUDED.account_id
                    RETURNING id
                    """);
            // Bind the endpoint and keys directly so Spring JDBC parameter tracing does not log them.
            statement.setObject(1, newId);
            statement.setObject(2, accountId);
            statement.setString(3, write.endpoint());
            statement.setBytes(4, ApiRequest.sha256(write.endpoint()));
            statement.setString(5, write.p256dh());
            statement.setString(6, write.auth());
            statement.setObject(7, registrationSession);
            return statement;
        }, (result, row) -> result.getObject("id", UUID.class));
        if (ids.isEmpty()) {
            throw new ApiFailure(PUSH_ENDPOINT_CONFLICT);
        }
        UUID id = ids.getFirst();
        reminders.scheduleForSubscription(id);
        return new Registration(id, newId.equals(id));
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revoke(UUID accountId, UUID subscriptionId) {
        reminders.lockAccount(accountId);
        if (jdbc.update("""
                UPDATE push_subscriptions
                SET revoked_at = COALESCE(revoked_at, CURRENT_TIMESTAMP),
                    updated_at = CASE WHEN revoked_at IS NULL THEN CURRENT_TIMESTAMP ELSE updated_at END
                WHERE id = ? AND account_id = ?
                """, subscriptionId, accountId) == 0) {
            throw new ApiFailure(NOT_FOUND);
        }
        reminders.cancelForSubscriptions(List.of(subscriptionId));
    }

    public void requireActive(UUID accountId, UUID subscriptionId) {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1 FROM push_subscriptions WHERE id = ? AND account_id = ? AND revoked_at IS NULL
                )
                """, Boolean.class, subscriptionId, accountId))) {
            throw new ApiFailure(NOT_FOUND);
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeForLogout(UUID accountId, String sessionId, UUID subscriptionId) {
        var sessions = jdbc.queryForList("""
                UPDATE spring_session SET push_logout_started = TRUE
                WHERE session_id = ? AND principal_name = ?
                RETURNING CAST(primary_id AS uuid)
                """, UUID.class, sessionId, accountId.toString());
        if (!sessions.isEmpty()) {
            reminders.lockAccount(accountId);
            var revoked = jdbc.queryForList("""
                    UPDATE push_subscriptions SET revoked_at = CURRENT_TIMESTAMP, updated_at = CURRENT_TIMESTAMP
                    WHERE account_id = ? AND (registered_session_id = ? OR id = ?) AND revoked_at IS NULL
                    RETURNING id
                    """, UUID.class, accountId, sessions.getFirst(), subscriptionId);
            reminders.cancelForSubscriptions(revoked);
        }
    }

    public record Registration(UUID id, boolean created) {
    }
}
