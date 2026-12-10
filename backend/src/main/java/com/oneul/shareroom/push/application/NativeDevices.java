package com.oneul.shareroom.push.application;

import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

@Service
public class NativeDevices {
    public record Registration(String platform, UUID deliveryToken) {}

    public record Device(UUID id, String platform, boolean active) {}

    private final JdbcTemplate jdbc;
    private final MeetingReminders locks;
    private final PushSubscriptions subscriptions;

    NativeDevices(JdbcTemplate jdbc, MeetingReminders locks, PushSubscriptions subscriptions) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.subscriptions = subscriptions;
    }

    @Transactional
    public Device register(UUID owner, String sessionId, UUID id, Registration input) {
        if (!"ANDROID".equals(input.platform()) || input.deliveryToken() == null)
            throw new ApiFailure(VALIDATION_FAILED);
        locks.lockAccount(owner);
        if (!Boolean.TRUE.equals(
                jdbc.queryForObject(
                        """
                        SELECT EXISTS(SELECT 1 FROM push_subscriptions s JOIN spring_session ss ON ss.primary_id::uuid=s.registered_session_id
                        WHERE s.id=? AND s.account_id=? AND s.revoked_at IS NULL AND ss.session_id=? AND NOT ss.push_logout_started)
                        """,
                        Boolean.class,
                        input.deliveryToken(),
                        owner,
                        sessionId))) throw new ApiFailure(NOT_FOUND);
        if (Boolean.TRUE.equals(
                jdbc.queryForObject(
                        "SELECT EXISTS(SELECT 1 FROM native_devices WHERE subscription_id=? AND"
                            + " id<>?)",
                        Boolean.class,
                        input.deliveryToken(),
                        id))) throw new ApiFailure(PUSH_ENDPOINT_CONFLICT);
        var previous =
                jdbc.queryForList(
                        "SELECT subscription_id FROM native_devices WHERE owner_id=? AND id=?",
                        UUID.class,
                        owner,
                        id);
        if (!previous.isEmpty() && !previous.getFirst().equals(input.deliveryToken()))
            subscriptions.revoke(owner, previous.getFirst());
        if (jdbc.update(
                        """
                        INSERT INTO native_devices VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET subscription_id=EXCLUDED.subscription_id
                        WHERE native_devices.owner_id=EXCLUDED.owner_id
                        """,
                        id,
                        owner,
                        input.deliveryToken())
                == 0) throw new ApiFailure(NOT_FOUND);
        return new Device(id, "ANDROID", true);
    }

    @Transactional
    public void remove(UUID owner, UUID id) {
        locks.lockAccount(owner);
        var rows =
                jdbc.queryForList(
                        "DELETE FROM native_devices WHERE owner_id=? AND id=? RETURNING"
                            + " subscription_id",
                        UUID.class,
                        owner,
                        id);
        if (rows.isEmpty()) throw new ApiFailure(NOT_FOUND);
        subscriptions.revoke(owner, rows.getFirst());
    }
}
