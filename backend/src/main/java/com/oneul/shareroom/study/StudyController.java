package com.oneul.shareroom.study;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/study")
class StudyController {
    private final StudyService study;

    StudyController(StudyService study) { this.study = study; }

    @GetMapping("/me")
    ResponseEntity<StudyRead.Me> me(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request) {
        return data(study.me(viewer(user, request)));
    }

    @GetMapping("/friends")
    ResponseEntity<StudyRead.Board> friends(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request) {
        return data(study.friends(viewer(user, request)));
    }

    @PutMapping("/goal")
    ResponseEntity<StudyRead.Me> goal(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        UUID actor = viewer(user, request);
        requireObjectSize(body, 4);
        JsonNode version = body.path("expectedVersion");
        JsonNode minutes = body.path("minutes");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 0
                || !minutes.isObject() || minutes.size() > 1440) throw new ApiFailure(VALIDATION_FAILED);
        String text = stringValue(body.path("date"));
        LocalDate date;
        try {
            date = LocalDate.parse(text);
        } catch (DateTimeParseException badDate) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        if (text.length() != 10 || date.getYear() < 1) throw new ApiFailure(VALIDATION_FAILED);
        // Sort by UUID so equivalent retries can serialize object properties in any order.
        var plan = new TreeMap<UUID, Integer>();
        int sum = 0;
        for (String field : minutes.propertyNames()) {
            int n = goalMinutes(minutes.get(field));
            sum += n;
            if (sum > 1440 || plan.put(parseUuid(field), n) != null) throw new ApiFailure(VALIDATION_FAILED);
        }
        var goal = new StudyRead.Goal(version.asInt(), goalMinutes(body.path("daily")), plan);
        return data(study.goal(actor, parseUuid(key), date, goal));
    }

    private int goalMinutes(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1 || value.asInt() > 1440) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return value.asInt();
    }

    @PostMapping("/timer")
    ResponseEntity<StudyRead.Me> timer(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        UUID actor = viewer(user, request);
        var action = enumValue(StudyService.Action.class, stringValue(body.path("action")));
        boolean linked = action == StudyService.Action.START && body.has("taskId");
        requireObjectSize(body, linked ? 3 : 2);
        UUID taskId = linked ? parseUuid(stringValue(body.path("taskId"))) : null;
        StudyService.Command command;
        if (action == StudyService.Action.START) {
            JsonNode minutes = body.path("minutes");
            if (!minutes.isIntegralNumber() || !minutes.canConvertToInt()
                    || minutes.asInt() < 1 || minutes.asInt() > 180) throw new ApiFailure(VALIDATION_FAILED);
            command = new StudyService.Command(action, minutes.asInt(), null);
        } else {
            command = new StudyService.Command(action, null, parseUuid(stringValue(body.path("sessionId"))));
        }
        return data(study.timer(actor, parseUuid(key), command, taskId));
    }

    @PutMapping("/sharing")
    ResponseEntity<StudyRead.Board> share(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        UUID actor = viewer(user, request);
        requireObjectSize(body, 3);
        requireObjectSize(body.path("expected"), 2);
        return data(study.share(actor, parseUuid(key), sharing(body), sharing(body.path("expected"))));
    }

    private StudyRead.Sharing sharing(JsonNode body) {
        var mode = enumValue(StudyRead.Mode.class, stringValue(body.path("mode")));
        JsonNode friends = body.path("friendIds");
        if (!friends.isArray() || friends.isEmpty() != (mode == StudyRead.Mode.PRIVATE)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var ids = new TreeSet<UUID>();
        for (JsonNode id : friends) {
            if (!ids.add(parseUuid(stringValue(id)))) throw new ApiFailure(VALIDATION_FAILED);
        }
        return new StudyRead.Sharing(mode, List.copyOf(ids));
    }

    private UUID viewer(AccountOidcUser user, HttpServletRequest request) {
        UUID actor = accountId(user);
        if (!Collections.list(request.getHeaders("X-Expected-Account")).equals(List.of(actor.toString()))) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        return actor;
    }

    private <T> ResponseEntity<T> data(T body) {
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(body);
    }
}
