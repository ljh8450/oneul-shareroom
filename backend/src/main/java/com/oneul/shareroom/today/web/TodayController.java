package com.oneul.shareroom.today.web;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.today.application.TodayService;
import com.oneul.shareroom.today.domain.PlannerDay;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import com.oneul.shareroom.today.domain.PlannerDay.UnplannedPage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
class TodayController {
    private final TodayService today;

    TodayController(TodayService today) {
        this.today = today;
    }

    @GetMapping("/api/today")
    ResponseEntity<PlannerDay> getToday(@AuthenticationPrincipal AccountOidcUser user, @org.springframework.web.bind.annotation.RequestParam(defaultValue="false") boolean pagedUnplanned) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(today.get(accountId(user), pagedUnplanned));
    }

    @GetMapping("/api/today/unplanned")
    ResponseEntity<UnplannedPage> unplanned(@AuthenticationPrincipal AccountOidcUser user,
            @org.springframework.web.bind.annotation.RequestParam(required=false) String cursor) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(today.unplannedPage(accountId(user), cursor));
    }

    @GetMapping("/api/today/tasks/{taskId}")
    ResponseEntity<PersonalTask> getTask(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String taskId) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(today.getTask(parseUuid(taskId), accountId(user)));
    }

    @PatchMapping("/api/today/tasks/{taskId}")
    ResponseEntity<PersonalTask> update(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String taskId, @RequestBody JsonNode body) {
        var task = today.update(parseUuid(taskId), accountId(user), PersonalTaskWrite.parse(body));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(task);
    }

    @PostMapping("/api/teams/{teamId}/meetings/{meetingId}/preparations/{preparationId}/capture")
    ResponseEntity<PersonalTask> capture(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String preparationId) {
        var result = today.capture(parseUuid(teamId), parseUuid(meetingId), parseUuid(preparationId), accountId(user));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(result.task());
    }
}
