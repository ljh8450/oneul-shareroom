package com.oneul.shareroom.calendar;

import static com.oneul.shareroom.api.ApiRequest.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;

import jakarta.servlet.http.HttpSession;

import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.time.LocalDate;
import java.util.*;

@RestController
@RequestMapping("/api/calendar")
class CalendarController {
    private final CalendarConnections calendars;

    CalendarController(CalendarConnections calendars) {
        this.calendars = calendars;
    }

    @GetMapping("/connections")
    Object list(@AuthenticationPrincipal AccountOidcUser user) {
        return Map.of("items", calendars.list(accountId(user)));
    }

    record Provider(String provider) {}

    @PostMapping("/connections")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Object begin(
            @AuthenticationPrincipal AccountOidcUser user,
            HttpSession session,
            @RequestBody Provider input) {
        if (!"GOOGLE".equals(input.provider()))
            throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return calendars.begin(accountId(user), session.getId());
    }

    @GetMapping("/oauth/callback")
    ResponseEntity<Void> callback(
            @AuthenticationPrincipal AccountOidcUser user,
            HttpSession session,
            @RequestParam String state,
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String error) {
        UUID owner = accountId(user);
        UUID id =
                calendars.finish(
                        owner, session.getId(), parseUuid(state), error == null ? code : null);
        String status =
                id == null
                        ? "incomplete"
                        : calendars.sync(owner, id).status().equals("ERROR")
                                ? "retry"
                                : "connected";
        return ResponseEntity.status(HttpStatus.FOUND)
                .header("Referrer-Policy", "no-referrer")
                .location(URI.create("/today?calendar=" + status))
                .build();
    }

    @PostMapping("/connections/{id}/sync")
    Object sync(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        return calendars.sync(accountId(user), id);
    }

    @DeleteMapping("/connections/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void disconnect(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        calendars.disconnect(accountId(user), id);
    }

    @GetMapping("/items")
    Object items(@AuthenticationPrincipal AccountOidcUser user, @RequestParam LocalDate date) {
        return Map.of("items", calendars.day(accountId(user), date));
    }
}
