package com.oneul.shareroom.today.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.today.application.TaskShares;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.api.ApiRequest.timestamp;
import static com.oneul.shareroom.today.web.PlannerController.response;
import static org.springframework.http.HttpStatus.CREATED;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.OK;

@RestController
@RequestMapping("/api/teams/{teamId}/meetings/{meetingId}/shared-tasks")
class TaskShareController {
    private final TaskShares shares;

    TaskShareController(TaskShares shares) {
        this.shares = shares;
    }

    @GetMapping
    ResponseEntity<TaskShares.Shares> list(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return response(OK).body(shares.list(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @GetMapping("/{id}")
    ResponseEntity<TaskShares.Share> get(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String id) {
        return response(OK).body(shares.get(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(id)));
    }

    @PostMapping
    ResponseEntity<TaskShares.Share> create(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 4);
        var due = body.path("shareDueAt");
        var expected = timestamp(body.path("expectedDueAt"));
        if (!due.isBoolean() || (!due.asBoolean() && expected != null)) throw new ApiFailure(VALIDATION_FAILED);
        var preview = new TaskShares.Preview(parseUuid(stringValue(body.path("sourceTaskId"))), due.asBoolean(),
                requiredText(stringValue(body.path("expectedTitle")), 120), expected);
        var created = shares.create(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key), preview);
        return response(created.created() ? CREATED : OK).body(created.share());
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String id) {
        shares.revoke(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(id));
        return response(NO_CONTENT).build();
    }
}
