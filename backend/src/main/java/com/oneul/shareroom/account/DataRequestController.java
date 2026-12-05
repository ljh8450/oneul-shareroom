package com.oneul.shareroom.account;

import java.io.IOException;
import java.util.List;

import com.oneul.shareroom.auth.AccountOidcUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/me/data-requests")
class DataRequestController {
    private final DataRequests requests;
    private final AccountDataArchive archive;
    private final SecurityContextLogoutHandler logout = new SecurityContextLogoutHandler();

    DataRequestController(DataRequests requests, AccountDataArchive archive) {
        this.requests = requests;
        this.archive = archive;
    }

    @GetMapping
    ResponseEntity<RequestList> list(@AuthenticationPrincipal AccountOidcUser user) {
        return respond(HttpStatus.OK, new RequestList(requests.list(accountId(user))));
    }

    @PostMapping
    ResponseEntity<DataRequests.Request> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        var kind = enumValue(DataRequests.Kind.class, stringValue(body.path("kind")));
        return respond(HttpStatus.ACCEPTED, requests.create(accountId(user), parseUuid(key), kind));
    }

    @GetMapping("/{requestId}")
    ResponseEntity<DataRequests.Request> get(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String requestId) {
        return respond(HttpStatus.OK, requests.get(accountId(user), parseUuid(requestId)));
    }

    @PostMapping("/{requestId}/confirm")
    ResponseEntity<DataRequests.Request> confirm(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String requestId,
            Authentication authentication, HttpServletRequest request, HttpServletResponse response) {
        var result = requests.confirm(accountId(user), parseUuid(requestId));
        if (result.status() == DataRequests.State.COMPLETED) logout.logout(request, response, authentication);
        return respond(HttpStatus.OK, result);
    }

    @GetMapping("/{requestId}/download")
    void download(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String requestId,
            HttpServletResponse response) throws IOException {
        archive.download(accountId(user), parseUuid(requestId), response);
    }

    @DeleteMapping("/{requestId}/download")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String requestId) {
        requests.revoke(accountId(user), parseUuid(requestId));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    private static <T> ResponseEntity<T> respond(HttpStatus status, T data) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(data);
    }

    record RequestList(List<DataRequests.Request> items) {}
}
