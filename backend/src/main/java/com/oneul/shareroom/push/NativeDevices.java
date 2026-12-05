package com.oneul.shareroom.push;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;

import jakarta.servlet.http.HttpSession;

import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping("/api/push/native-devices")
class NativeDevices {
    record Registration(String platform, UUID deliveryToken) {}

    record Device(UUID id, String platform, boolean active) {}

    private final JdbcTemplate jdbc;
    private final MeetingReminders locks;
    private final PushSubscriptions subscriptions;

    NativeDevices(JdbcTemplate jdbc, MeetingReminders locks, PushSubscriptions subscriptions) {
        this.jdbc = jdbc;
        this.locks = locks;
        this.subscriptions = subscriptions;
    }

    @PutMapping("/{id}")
    @Transactional
    public Device register(
            @AuthenticationPrincipal AccountOidcUser user,
            HttpSession session,
            @PathVariable UUID id,
            @RequestBody Registration input) {
        UUID owner = accountId(user);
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
                        session.getId()))) throw new ApiFailure(NOT_FOUND);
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

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void remove(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        UUID owner = accountId(user);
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
