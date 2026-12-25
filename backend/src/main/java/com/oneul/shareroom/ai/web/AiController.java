package com.oneul.shareroom.ai.web;

import com.oneul.shareroom.ai.application.AiJobs;
import com.oneul.shareroom.ai.application.AiSources;
import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiRequest.accountId;

import com.oneul.shareroom.auth.AccountOidcUser;

import org.springframework.http.*;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.*;

import tools.jackson.databind.JsonNode;

import java.util.*;

@RestController
class AiController {
    private final AiJobs jobs;
    private final AiSources sources;
    private final com.oneul.shareroom.today.application.AiPlannerEdits planner;

    AiController(AiJobs jobs, AiSources sources, com.oneul.shareroom.today.application.AiPlannerEdits planner) {
        this.jobs = jobs;
        this.sources = sources;
        this.planner = planner;
    }

    @ModelAttribute
    void privateResponse(jakarta.servlet.http.HttpServletResponse response) {
        response.setHeader(
                HttpHeaders.CACHE_CONTROL,
                com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE);
    }

    @GetMapping("/api/ai/planner-targets")
    Object targets(
            @AuthenticationPrincipal AccountOidcUser user, @RequestParam java.time.LocalDate date) {
        return planner.candidates(accountId(user), date);
    }

    @GetMapping("/api/ai/jobs")
    Object list(
            @AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) UUID teamId,
            @RequestParam(required = false) UUID meetingId) {
        return jobs.list(accountId(user), teamId, meetingId);
    }

    @PostMapping("/api/ai/jobs")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Object start(
            @AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestParam MultiValueMap<String, String> parameters,
            @RequestBody JsonNode body) {
        return jobs.start(accountId(user), key, AiInput.parse(body), omitMedia(parameters));
    }

    @GetMapping("/api/ai/jobs/{id}/current")
    Object current(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        return jobs.current(accountId(user), id);
    }

    @GetMapping("/api/ai/jobs/{id}")
    Object get(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id,
            @RequestParam MultiValueMap<String, String> parameters) {
        return jobs.get(accountId(user), id, omitMedia(parameters));
    }

    private static boolean omitMedia(MultiValueMap<String, String> parameters) {
        var values = parameters.get("omitMedia");
        if (values == null) return false;
        if (!values.equals(List.of("1"))) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return true;
    }

    @GetMapping("/api/ai/jobs/{id}/status")
    Object status(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        return jobs.status(accountId(user), id);
    }

    @PostMapping("/api/ai/jobs/{id}/retry")
    @ResponseStatus(HttpStatus.ACCEPTED)
    Object retry(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable UUID id,
            @RequestHeader(value = "Idempotency-Key", required = false) UUID key,
            @RequestParam MultiValueMap<String, String> parameters,
            @RequestBody JsonNode body) {
        return jobs.retry(accountId(user), id, body, key == null ? UUID.randomUUID() : key, omitMedia(parameters));
    }

    @DeleteMapping("/api/ai/jobs/{id}/result")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteResult(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        jobs.delete(accountId(user), id, false);
    }

    @DeleteMapping("/api/ai/jobs/{id}/input")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteInput(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id) {
        jobs.delete(accountId(user), id, true);
    }

    @PostMapping("/api/ai/jobs/{id}/applications")
    ResponseEntity<?> apply(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key,
            @RequestBody JsonNode body) {
        var applied = jobs.apply(accountId(user), id, key, body);
        return ResponseEntity.status(applied.created() ? 201 : 200).body(applied.application());
    }

    @PostMapping("/api/ai/jobs/{id}/applications/{app}/undo")
    Object undo(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable UUID id,
            @PathVariable UUID app,
            @RequestHeader("Idempotency-Key") UUID key) {
        return jobs.undo(accountId(user), id, app, key);
    }

    static final String CONSENT = "/api/teams/{team}/meetings/{meeting}/recording-consent/me";

    @GetMapping(CONSENT)
    Object consent(
            @AuthenticationPrincipal AccountOidcUser user,
            jakarta.servlet.http.HttpServletResponse response,
            @PathVariable UUID team,
            @PathVariable UUID meeting,
            @RequestHeader(value = "X-Expected-Account", required = false) String expected,
            @RequestHeader(value = "X-Current-View", required = false) String previous,
            @RequestParam MultiValueMap<String, String> parameters) {
        var recording = parameters.get("record");
        var actor = accountId(user);
        if (recording == null) {
            var current = sources.consentStatus(team, meeting, actor);
            if (actor.toString().equals(expected) && current.sameView(previous)) {
                response.setStatus(HttpStatus.NO_CONTENT.value());
                response.setHeader("X-Same-View", "1");
                return null;
            }
            return current;
        }
        if (!recording.equals(List.of("1"))) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return sources.recorderStatus(team, meeting, actor);
    }

    @PutMapping(CONSENT)
    Object consent(
            @AuthenticationPrincipal AccountOidcUser user,
            @PathVariable UUID team,
            @PathVariable UUID meeting,
            @RequestBody JsonNode body) {
        return sources.consent(team, meeting, accountId(user), body);
    }
}
