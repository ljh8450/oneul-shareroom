package com.oneul.shareroom.community;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;
import static com.oneul.shareroom.community.Community.*;

@RestController
@RequestMapping("/api/community")
class CommunityController {
    private final CommunityRead read;
    private final CommunityService service;

    CommunityController(CommunityRead read, CommunityService service) {
        this.read = read;
        this.service = service;
    }

    @GetMapping
    ResponseEntity<Board> browse(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestParam(required = false) String kind, @RequestParam(required = false) String topic,
            @RequestParam(required = false) String slot, @RequestParam(defaultValue = "0") int page) {
        UUID actor = actor(user, request);
        if (page < 0 || page > 100) throw new ApiFailure(VALIDATION_FAILED);
        return data(read.board(actor, new Filter(kind == null ? null : enumValue(Kind.class, kind),
                topic == null ? null : enumValue(Topic.class, topic),
                slot == null ? null : enumValue(Slot.class, slot), page)));
    }

    @PostMapping("/posts")
    ResponseEntity<Result> publish(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        UUID actor = actor(user, request);
        var kind = field(body, Kind.class, "kind");
        requireObjectSize(body, kind == Kind.TEAM ? 7 : 6);
        consent(body);
        var draft = new Draft(kind, field(body, Topic.class, "topic"), field(body, Slot.class, "slot"),
                field(body, Rhythm.class, "rhythm"), field(body, Style.class, "style"),
                kind == Kind.TEAM ? parseUuid(stringValue(body.path("teamId"))) : null);
        service.publish(actor, parseUuid(key), draft);
        return data(new Result(null));
    }

    @PostMapping("/posts/{id}")
    ResponseEntity<Result> change(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = actor(user, request);
        var action = field(body, Action.class, "action");
        requireObjectSize(body, action == Action.APPLY ? 3 : action == Action.FLAG ? 2 : 1);
        if (action == Action.APPLY) consent(body);
        service.change(actor, parseUuid(key), parseUuid(id), new Change(action,
                action == Action.APPLY ? field(body, Intent.class, "intent") : null,
                action == Action.FLAG ? field(body, Flag.class, "reason") : null));
        return data(new Result(null));
    }

    @PostMapping("/applications/{id}")
    ResponseEntity<Result> decide(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @PathVariable String id, @RequestBody JsonNode body) {
        var actor = actor(user, request);
        var decision = field(body, Decision.class, "action");
        if (decision == Decision.APPROVE || decision == Decision.JOIN) {
            requireObjectSize(body, 2);
            consent(body);
        } else requireObjectSize(body, 1);
        return data(service.decide(actor, parseUuid(key), parseUuid(id), decision));
    }

    @PostMapping("/blocks/{id}/remove")
    ResponseEntity<Result> unblock(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @PathVariable String id) {
        service.unblock(actor(user, request), parseUuid(key), parseUuid(id));
        return data(new Result(null));
    }

    private static void consent(JsonNode body) {
        var agree = body.path("agree");
        if (!agree.isBoolean() || !agree.asBoolean()) throw new ApiFailure(VALIDATION_FAILED);
    }

    private static <T extends Enum<T>> T field(JsonNode body, Class<T> type, String name) {
        return enumValue(type, stringValue(body.path(name)));
    }

    private static UUID actor(AccountOidcUser user, HttpServletRequest request) {
        UUID actor = accountId(user);
        if (!Collections.list(request.getHeaders("X-Expected-Account")).equals(List.of(actor.toString()))) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        return actor;
    }

    private static <T> ResponseEntity<T> data(T body) {
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(body);
    }
}
