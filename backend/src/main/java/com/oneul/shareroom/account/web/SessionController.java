package com.oneul.shareroom.account.web;

import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.account.application.AccountService;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import com.oneul.shareroom.chat.ChatService;
import com.oneul.shareroom.push.application.PushSubscriptions;
import com.oneul.shareroom.support.OperatorScope;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.team.domain.Team;
import com.oneul.shareroom.today.application.TodayService;
import com.oneul.shareroom.today.domain.PlannerDay;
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
    private static final String INCLUDE_TODAY = AccountService.VerifiedToday.HEADER;
    private static final String INCLUDE_TEAMS = "X-Include-Teams";
    private final TeamService teams;
    private final AccountService accountService;
    private final TodayService today;
    private final ApiSecurityErrors errors;
    private final PushSubscriptions pushSubscriptions;
    private final OperatorScope operators;
    private final Clock clock;
    private final SecurityContextLogoutHandler logoutHandler = new SecurityContextLogoutHandler();

    SessionController(AccountService accountService, TodayService today, TeamService teams, ApiSecurityErrors errors,
            PushSubscriptions pushSubscriptions, OperatorScope operators, Clock clock) {
        this.clock = clock;
        this.accountService = accountService;
        this.today = today;
        this.teams = teams;
        this.errors = errors;
        this.pushSubscriptions = pushSubscriptions;
        this.operators = operators;
    }

    @GetMapping("/me")
    ResponseEntity<?> me(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            HttpServletResponse response)
            throws IOException {
        if (user == null) {
            errors.loginRequired(response);
            return null;
        }
        var profile = profile(user.getAccountId(), request);
        if (profile.isEmpty()) {
            errors.loginRequired(response);
            return null;
        }
        var account = currentAccount(user, profile.orElseThrow());
        if ("1".equals(request.getHeader(INCLUDE_TEAMS))) {
            return sessionData(new TeamsEntry(account, account.id(), teams.list(account.id())));
        }
        return sessionData(account);
    }

    @GetMapping(value = "/me", headers = INCLUDE_TODAY + "=1")
    ResponseEntity<TodayEntry> todayEntry(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request) {
        var actor = ApiRequest.accountId(user);
        var snapshot = request.getAttribute(AccountService.VerifiedToday.class.getName());
        var entry = snapshot instanceof AccountService.VerifiedToday verified && actor.equals(verified.viewer())
                ? verified : today.entry(actor).orElseThrow(() -> new ApiFailure(ApiFailure.Reason.AUTH_REQUIRED));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).varyBy(INCLUDE_TODAY, INCLUDE_TEAMS)
                .header("X-Today-Panels", "1")
                .body(new TodayEntry(currentAccount(user, entry.profile(), entry.day().date()), actor, entry.day()));
    }

    private Optional<AccountService.Profile> profile(UUID actor, HttpServletRequest request) {
        var snapshot = request.getAttribute(AccountService.VerifiedProfile.class.getName());
        if (snapshot instanceof AccountService.VerifiedProfile verified && actor.equals(verified.viewer())) {
            return Optional.of(verified.profile());
        }
        return accountService.profile(actor);
    }

    private static <T> ResponseEntity<T> sessionData(T data) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).varyBy(INCLUDE_TODAY, INCLUDE_TEAMS).body(data);
    }

    @GetMapping("/friends/entry")
    ResponseEntity<FriendEntry> friendEntry(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request) {
        var actor = ApiRequest.accountId(user);
        var snapshot = request.getAttribute(AccountService.FriendEntry.class.getName());
        var entry = snapshot instanceof AccountService.FriendEntry verified && actor.equals(verified.viewer())
                ? verified : accountService.friendEntry(actor).orElseThrow(() -> new ApiFailure(ApiFailure.Reason.AUTH_REQUIRED));
        var account = currentAccount(user, entry.profile());
        return privateData(new FriendEntry(account, account.id(), entry.items()));
    }

    @PostMapping("/me/first-guide")
    ResponseEntity<Boolean> claimGuide(@AuthenticationPrincipal AccountOidcUser user) {
        return privateData(accountService.claimGuide(ApiRequest.accountId(user)));
    }

    @PatchMapping("/me")
    ResponseEntity<Me> updateProfile(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        UUID id = ApiRequest.accountId(user);
        ApiRequest.requireObjectSize(body, 1);
        var profile = accountService.updateDisplayName(id, ApiRequest.stringValue(body.path("displayName")));
        return privateData(currentAccount(user, profile));
    }

    private Me currentAccount(AccountOidcUser user, AccountService.Profile profile) {
        return currentAccount(user, profile, LocalDate.ofInstant(clock.instant(), SEOUL));
    }

    private Me currentAccount(AccountOidcUser user, AccountService.Profile profile, LocalDate date) {
        boolean master = operators.isMaster(user);
        return new Me(user.getAccountId(), profile.displayName(), profile.guidePending(),
                date, SEOUL.getId(), profile.operator(),
                master, master || profile.aiReader(), profile.incidentOperator());
    }

    private static <T> ResponseEntity<T> privateData(T data) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(data);
    }

    @GetMapping("/csrf")
    ResponseEntity<Csrf> csrf(CsrfToken token, @AuthenticationPrincipal AccountOidcUser user) {
        return privateData(new Csrf(token.getHeaderName(), token.getToken(), ApiRequest.accountId(user)));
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

    private record FriendEntry(Me account, UUID viewer, List<ChatService.Friend> items) {}
    private record TodayEntry(Me account, UUID viewer, PlannerDay day) {}
    private record TeamsEntry(Me account, UUID viewer, List<Team> items) {}

    private record Csrf(String headerName, String token, UUID viewer) {
    }
}
