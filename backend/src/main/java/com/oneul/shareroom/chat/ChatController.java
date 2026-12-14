package com.oneul.shareroom.chat;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class ChatController {
    private final ChatService chats;

    ChatController(ChatService chats) {
        this.chats = chats;
    }

    @GetMapping("/friends")
    ResponseEntity<ChatService.Inbox> friends(@AuthenticationPrincipal AccountOidcUser user) {
        return data(chats.friends(accountId(user)));
    }

    @PostMapping("/friends")
    ResponseEntity<Void> request(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        chats.request(accountId(user), parseUuid(stringValue(body.path("accountId"))));
        return done();
    }

    @PostMapping("/friends/{id}/accept")
    ResponseEntity<Void> accept(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id) {
        chats.accept(accountId(user), parseUuid(id));
        return done();
    }

    @DeleteMapping("/friends/{id}")
    ResponseEntity<Void> end(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
                             @RequestParam boolean accepted) {
        chats.end(accountId(user), parseUuid(id), accepted);
        return done();
    }

    @GetMapping("/friends/{id}/chat")
    ResponseEntity<ChatService.History> directHistory(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String id, @RequestParam(required = false) String cursor) {
        return data(chats.directHistory(accountId(user), parseUuid(id), before(cursor)));
    }

    @GetMapping("/teams/{id}/chat")
    ResponseEntity<ChatService.History> teamHistory(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String id, @RequestParam(required = false) String cursor) {
        return data(chats.teamHistory(accountId(user), parseUuid(id), before(cursor)));
    }

    @PostMapping("/friends/{id}/chat")
    ResponseEntity<Void> sendDirect(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        chats.sendDirect(accountId(user), parseUuid(id), parseUuid(key), stringValue(body.path("body")));
        return done();
    }

    @PostMapping("/teams/{id}/chat")
    ResponseEntity<Void> sendTeam(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        chats.sendTeam(accountId(user), parseUuid(id), parseUuid(key), stringValue(body.path("body")));
        return done();
    }

    private long before(String cursor) {
        if (cursor == null) return Long.MAX_VALUE;
        try {
            long value = Long.parseLong(cursor);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) { }
        throw new ApiFailure(VALIDATION_FAILED);
    }

    private <T> ResponseEntity<T> data(T value) {
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(value);
    }

    private ResponseEntity<Void> done() {
        return ResponseEntity.noContent().header("Cache-Control", PRIVATE_NO_STORE).build();
    }
}
