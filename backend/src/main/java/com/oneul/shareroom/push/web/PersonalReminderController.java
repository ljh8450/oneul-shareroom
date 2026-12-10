package com.oneul.shareroom.push.web;

import java.util.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.push.application.PersonalReminders;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.*;

@RestController
@RequestMapping("/api/planner")
class PersonalReminderController {
    private final PersonalReminders reminders;

    PersonalReminderController(PersonalReminders reminders) {
        this.reminders = reminders;
    }

    @GetMapping("/reminders")
    Object list(@AuthenticationPrincipal AccountOidcUser user) {
        return Map.of("items", reminders.list(accountId(user)));
    }

    @GetMapping("/reminder-targets/{kind}/{id}")
    Object target(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable PersonalReminders.Kind kind,
            @PathVariable UUID id) {
        return reminders.target(accountId(user), kind, id);
    }

    @GetMapping("/reminders/{id}")
    Object open(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        return reminders.open(accountId(user), id);
    }

    @PutMapping("/reminders/{kind}/{id}")
    Object set(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable PersonalReminders.Kind kind,
            @PathVariable UUID id,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 2);
        if (!body.path("enabled").isBoolean() || !body.has("remindAt"))
            throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return reminders.set(
                accountId(user),
                kind,
                id,
                body.path("enabled").asBoolean(),
                timestamp(body.path("remindAt")));
    }
}
