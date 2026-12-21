package com.oneul.shareroom.account.web;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

import com.oneul.shareroom.account.application.AccountService;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import com.oneul.shareroom.incident.IncidentAccess;
import com.oneul.shareroom.push.application.PushSubscriptions;
import com.oneul.shareroom.support.OperatorScope;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class SessionController {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final AccountService accountService;
    private final ApiSecurityErrors errors;
    private final PushSubscriptions pushSubscriptions;
    private final OperatorScope operators;
    private final IncidentAccess incidents;
    private final Clock clock;
    private final SecurityContextLogoutHandler logoutHandler = new SecurityContextLogoutHandler();

    SessionController(AccountService accountService, ApiSecurityErrors errors,
            PushSubscriptions pushSubscriptions, OperatorScope operators, IncidentAccess incidents, Clock clock) {
        this.clock = clock;
        this.accountService = accountService;
        this.errors = errors;
        this.pushSubscriptions = pushSubscriptions;
        this.operators = operators;
        this.incidents = incidents;
    }

    @GetMapping("/me")
    ResponseEntity<Me> me(@AuthenticationPrincipal AccountOidcUser user, HttpServletResponse response)
            throws IOException {
        if (user == null) {
            errors.loginRequired(response);
            return null;
        }
        var profile = accountService.profile(user.getAccountId());
        if (profile.isEmpty()) {
            errors.loginRequired(response);
            return null;
        }
        return meResponse(user, profile.orElseThrow());
    }

    @PostMapping("/me/first-guide")
    ResponseEntity<Boolean> claimGuide(@AuthenticationPrincipal AccountOidcUser user) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(accountService.claimGuide(ApiRequest.accountId(user)));
    }

    @PatchMapping("/me")
    ResponseEntity<Me> updateProfile(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        UUID id = ApiRequest.accountId(user);
        ApiRequest.requireObjectSize(body, 1);
        accountService.updateDisplayName(id, ApiRequest.stringValue(body.path("displayName")));
        return meResponse(user, accountService.profile(id).orElseThrow());
    }

    private ResponseEntity<Me> meResponse(AccountOidcUser user, AccountService.Profile profile) {
        UUID id = user.getAccountId();
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(new Me(id, profile.displayName(), profile.guidePending(), LocalDate.ofInstant(clock.instant(), SEOUL), SEOUL.getId(), operators.hasAccess(id),
                        operators.isMaster(user), operators.canReadAiUsage(user), incidents.canManage(id)));
    }

    @GetMapping("/csrf")
    ResponseEntity<Csrf> csrf(CsrfToken token) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(new Csrf(token.getHeaderName(), token.getToken()));
    }

    @PostMapping("/logout")
    void logout(HttpServletRequest request, HttpServletResponse response, Authentication authentication,
            @AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader(value = "X-Push-Subscription-Id", required = false) String subscriptionId) {
        var session = request.getSession(false);
        if (user != null && session != null) {
            UUID device = subscriptionId == null ? null : ApiRequest.parseUuid(subscriptionId);
            pushSubscriptions.revokeForLogout(user.getAccountId(), session.getId(), device);
        }
        logoutHandler.logout(request, response, authentication);
        response.setStatus(HttpStatus.NO_CONTENT.value());
        response.setHeader(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
    }

    private record Me(UUID id, String displayName, boolean guidePending, LocalDate today, String timeZone, boolean operator, boolean master, boolean aiUsage, boolean incidentOperator) {
    }

    private record Csrf(String headerName, String token) {
    }
}
