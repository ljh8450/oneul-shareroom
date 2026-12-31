package com.oneul.shareroom.today.web;

import java.util.Collections;
import java.util.List;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.today.application.PersonalEvents;
import com.oneul.shareroom.today.application.TodayService;
import com.oneul.shareroom.today.domain.PlannerChanges;
import com.oneul.shareroom.today.domain.PlannerDay;
import com.oneul.shareroom.today.domain.PlannerDay.CalendarDay;
import com.oneul.shareroom.today.domain.PlannerDay.Dashboard;
import com.oneul.shareroom.today.domain.PlannerDay.Event;
import com.oneul.shareroom.today.domain.PlannerDay.PersonalTask;
import com.oneul.shareroom.today.domain.PlannerDay.TaskList;
import com.oneul.shareroom.today.domain.PlannerDay.TaskState;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/planner")
class PlannerController {
    private final TodayService tasks;
    private final PersonalEvents events;

    PlannerController(TodayService tasks, PersonalEvents events) {
        this.tasks = tasks;
        this.events = events;
    }

    @GetMapping("/days/{date}")
    ResponseEntity<PlannerDay> day(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String date,
            @RequestParam(defaultValue = "false") boolean pagedUnplanned) {
        return response(HttpStatus.OK).body(tasks.day(accountId(user), PlannerChanges.date(date), pagedUnplanned));
    }

    @GetMapping("/months/{month}")
    ResponseEntity<java.util.List<CalendarDay>> month(
            @AuthenticationPrincipal AccountOidcUser user, @PathVariable String month) {
        return response(HttpStatus.OK).body(tasks.month(accountId(user), PlannerChanges.date(month + "-01")));
    }

    @GetMapping("/dashboard/{period}/{date}")
    ResponseEntity<Dashboard> dashboard(@AuthenticationPrincipal AccountOidcUser user, HttpServletRequest request,
            @PathVariable String period, @PathVariable String date) {
        var viewer = accountId(user);
        if (!Collections.list(request.getHeaders("X-Expected-Account")).equals(List.of(viewer.toString()))) {
            throw new ApiFailure(ApiFailure.Reason.FORBIDDEN);
        }
        return response(HttpStatus.OK).body(tasks.dashboard(viewer, period, PlannerChanges.date(date)));
    }

    @GetMapping("/tasks")
    ResponseEntity<TaskList> listTasks(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") String limit,
            @RequestParam(required = false) String state) {
        int pageSize = PlannerWrite.positiveInteger(limit);
        if (pageSize > 100) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        TaskState filter;
        try {
            filter = state == null ? null : TaskState.valueOf(state);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return response(HttpStatus.OK).body(tasks.listTasks(accountId(user),
                cursor == null ? null : parseUuid(cursor), pageSize, filter));
    }

    @GetMapping("/tasks/{taskId}")
    ResponseEntity<PersonalTask> task(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String taskId) {
        return response(HttpStatus.OK).body(tasks.getTask(parseUuid(taskId), accountId(user)));
    }

    @PostMapping("/tasks")
    ResponseEntity<PersonalTask> createTask(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var result = tasks.createTask(accountId(user), parseUuid(key), PlannerWrite.task(body));
        return response(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.task());
    }

    @PutMapping("/tasks/{taskId}")
    ResponseEntity<PersonalTask> updateTask(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String taskId, @RequestBody JsonNode body) {
        return response(HttpStatus.OK).body(tasks.updateManualTask(parseUuid(taskId), accountId(user), PlannerWrite.taskUpdate(body)));
    }

    @DeleteMapping("/tasks/{taskId}")
    ResponseEntity<Void> deleteTask(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String taskId, @RequestParam(required = false) String expectedVersion) {
        tasks.deleteManualTask(parseUuid(taskId), accountId(user), PlannerWrite.positiveInteger(expectedVersion));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @GetMapping("/events/{eventId}")
    ResponseEntity<Event> event(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String eventId) {
        return response(HttpStatus.OK).body(events.get(parseUuid(eventId), accountId(user)));
    }

    @PostMapping("/events")
    ResponseEntity<Event> createEvent(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var result = events.create(accountId(user), parseUuid(key), PlannerWrite.event(body));
        return response(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.event());
    }

    @PutMapping("/events/{eventId}")
    ResponseEntity<Event> updateEvent(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String eventId, @RequestBody JsonNode body) {
        return response(HttpStatus.OK).body(events.update(parseUuid(eventId), accountId(user), PlannerWrite.eventUpdate(body)));
    }

    @DeleteMapping("/events/{eventId}")
    ResponseEntity<Void> deleteEvent(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String eventId, @RequestParam(required = false) String expectedVersion) {
        events.delete(parseUuid(eventId), accountId(user), PlannerWrite.positiveInteger(expectedVersion));
        return response(HttpStatus.NO_CONTENT).build();
    }

    static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
    }
}
