package com.oneul.shareroom.push.web;

import java.io.IOException;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.push.application.PushSubscriptions;
import com.oneul.shareroom.push.domain.PushKeys;
import com.oneul.shareroom.push.domain.SubscriptionInput;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.SERVER_ERROR;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/push")
class PushController {
    private static final int MAX_REGISTRATION_BYTES = 16 * 1024;
    private final PushSubscriptions subscriptions;
    private final ObjectMapper json;
    private final String publicKey;

    PushController(PushSubscriptions subscriptions, ObjectMapper json,
            @Value("${SHAREROOM_VAPID_PUBLIC_KEY:}") String publicKey) {
        this.subscriptions = subscriptions;
        this.json = json;
        this.publicKey = publicKey;
    }

    @GetMapping("/config")
    ResponseEntity<PushConfig> config(@AuthenticationPrincipal AccountOidcUser user) {
        ApiRequest.accountId(user);
        if (publicKey.indexOf('=') >= 0 || !PushKeys.validPublicKey(publicKey)) {
            throw new ApiFailure(SERVER_ERROR);
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(new PushConfig(publicKey));
    }

    @PostMapping(value = "/subscriptions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<PushRegistered> register(@AuthenticationPrincipal AccountOidcUser user,
            HttpServletRequest request) {
        UUID accountId = ApiRequest.accountId(user);
        var session = request.getSession(false);
        if (session == null) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        var registration = subscriptions.register(accountId, session.getId(), readRegistration(request));
        return ResponseEntity.status(registration.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(new PushRegistered(registration.id()));
    }

    @DeleteMapping("/subscriptions/{subscriptionId}")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String subscriptionId) {
        subscriptions.revoke(ApiRequest.accountId(user), ApiRequest.parseUuid(subscriptionId));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    @GetMapping("/subscriptions/{subscriptionId}")
    ResponseEntity<Void> status(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String subscriptionId) {
        subscriptions.requireActive(ApiRequest.accountId(user), ApiRequest.parseUuid(subscriptionId));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    private SubscriptionInput readRegistration(HttpServletRequest request) {
        // Read directly so MVC request-body tracing never renders subscription credentials.
        try {
            byte[] body = request.getInputStream().readNBytes(MAX_REGISTRATION_BYTES + 1);
            if (body.length > MAX_REGISTRATION_BYTES) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
            return PushWrite.parse(json.readTree(body));
        } catch (IOException | JacksonException malformed) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private record PushConfig(String publicKey) {
    }

    private record PushRegistered(UUID id) {
    }
}
