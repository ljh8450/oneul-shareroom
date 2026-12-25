package com.oneul.shareroom.notice.web;

import java.util.UUID;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.notice.application.Notices;
import com.oneul.shareroom.notice.application.TeamNoticeSettings;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.optionalUuid;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
class NoticeController {
    private final Notices notices;

    private final TeamNoticeSettings settings;

    NoticeController(Notices notices, TeamNoticeSettings settings) {
        this.settings = settings;
        this.notices = notices;
    }

    @GetMapping("/api/teams/{teamId}/notice-policy")
    ResponseEntity<TeamNoticeSettings.Policy> policy(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID teamId) {
        return respond(HttpStatus.OK, settings.forLeader(teamId, accountId(user)));
    }

    @PutMapping("/api/teams/{teamId}/notice-policy")
    ResponseEntity<TeamNoticeSettings.Policy> policy(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID teamId,
            @RequestBody JsonNode body) {
        return respond(HttpStatus.OK, settings.setPolicy(teamId, accountId(user), body));
    }

    @GetMapping("/api/teams/{teamId}/notice-preferences/me")
    ResponseEntity<TeamNoticeSettings.MySettings> mine(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID teamId) {
        return respond(HttpStatus.OK, settings.mine(teamId, accountId(user)));
    }

    @PutMapping("/api/teams/{teamId}/notice-preferences/me")
    ResponseEntity<TeamNoticeSettings.MySettings> mine(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID teamId,
            @RequestBody JsonNode body) {
        return respond(HttpStatus.OK, settings.setMine(teamId, accountId(user), body));
    }

    @GetMapping("/api/inbox/unread-count")
    Notices.UnreadCount unreadCount(@AuthenticationPrincipal AccountOidcUser user,
            jakarta.servlet.http.HttpServletResponse response,
            @RequestHeader(value = "X-Expected-Account", required = false) String expected,
            @RequestHeader(value = "X-Current-View", required = false) String previous) {
        var current = notices.unreadCount(accountId(user));
        response.setHeader(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
        // A client hint never skips the authoritative read or changes its scope.
        if (current.viewer().toString().equals(expected)
                && (current.notices() + ":" + current.interactions()).equals(previous)) {
            response.setStatus(HttpStatus.NO_CONTENT.value());
            response.setHeader("X-Same-View", "1");
            return null;
        }
        return current;
    }

    @GetMapping("/api/notices")
    ResponseEntity<Notices.Inbox> inbox(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "30") String limit) {
        return respond(HttpStatus.OK, notices.inbox(accountId(user), Notices.Page.parse(cursor, limit)));
    }

    @PutMapping("/api/notices/{noticeId}/read")
    ResponseEntity<Notices.InboxNotice> read(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String noticeId) {
        return respond(HttpStatus.OK, notices.markRead(accountId(user), parseUuid(noticeId)));
    }

    @GetMapping("/api/teams/{teamId}/notices")
    ResponseEntity<Notices.DispatchList> history(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        return respond(HttpStatus.OK, notices.history(parseUuid(teamId), accountId(user), Notices.Page.parse(cursor, limit)));
    }

    @PostMapping({"/api/teams/{teamId}/notices", "/api/teams/{teamId}/meetings/{meetingId}/notices"})
    ResponseEntity<Notices.Dispatch> compose(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable(required = false) String meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        return respond(HttpStatus.ACCEPTED, notices.compose(parseUuid(teamId), optionalUuid(meetingId), accountId(user),
                parseUuid(key), NoticeInputs.parseCompose(body)));
    }

    @DeleteMapping("/api/teams/{teamId}/notices/{noticeId}")
    ResponseEntity<Void> cancel(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String noticeId) {
        notices.cancel(parseUuid(teamId), parseUuid(noticeId), accountId(user));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    @PostMapping("/api/teams/{teamId}/meetings/{meetingId}/minutes/{publicationId}/absent-notice")
    ResponseEntity<Notices.Dispatch> notifyAbsent(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String publicationId,
            @RequestHeader("Idempotency-Key") String key) {
        return respond(HttpStatus.ACCEPTED, notices.notifyAbsent(parseUuid(teamId), parseUuid(meetingId),
                parseUuid(publicationId), accountId(user), parseUuid(key)));
    }

    private static <T> ResponseEntity<T> respond(HttpStatus status, T data) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(data);
    }
}
