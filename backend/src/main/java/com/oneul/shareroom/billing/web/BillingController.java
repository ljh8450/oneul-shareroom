package com.oneul.shareroom.billing.web;

import com.oneul.shareroom.billing.application.TeamBilling;
import com.oneul.shareroom.billing.infrastructure.StripeBilling;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
class BillingController {
    private final TeamBilling billing;
    private final StripeBilling stripe;
    private final ObjectMapper json;

    BillingController(TeamBilling billing, StripeBilling stripe, ObjectMapper json) {
        this.billing = billing;
        this.stripe = stripe;
        this.json = json;
    }

    @GetMapping("/billing/plans")
    ResponseEntity<Map<String, List<TeamBilling.Plan>>> plans() {
        return ResponseEntity.ok()
                .cacheControl(org.springframework.http.CacheControl.noStore())
                .body(Map.of("items", billing.plans()));
    }

    @GetMapping("/teams/{teamId}/billing")
    ResponseEntity<TeamBilling.View> view(
            @PathVariable String teamId, @AuthenticationPrincipal AccountOidcUser user) {
        return ResponseEntity.ok()
                .header("Cache-Control", PRIVATE_NO_STORE)
                .body(billing.view(parseUuid(teamId), accountId(user)));
    }

    @PostMapping("/teams/{teamId}/billing/checkout")
    ResponseEntity<StripeBilling.Redirect> checkout(
            @PathVariable String teamId,
            @AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        var session =
                billing.checkout(
                        parseUuid(teamId),
                        accountId(user),
                        parseUuid(key),
                        stringValue(body.path("planKey")));
        return ResponseEntity.status(session.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header("Cache-Control", PRIVATE_NO_STORE)
                .body(session.redirect());
    }

    @PostMapping("/teams/{teamId}/billing/portal")
    ResponseEntity<StripeBilling.Redirect> portal(
            @PathVariable String teamId, @AuthenticationPrincipal AccountOidcUser user) {
        return ResponseEntity.ok()
                .header("Cache-Control", PRIVATE_NO_STORE)
                .body(billing.portal(parseUuid(teamId), accountId(user)));
    }

    @PostMapping(path = "/billing/events", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void event(
            @RequestHeader(value = "Stripe-Signature", required = false) String signature,
            @RequestBody byte[] body) {
        stripe.verify(body, signature);
        try {
            var event = json.readTree(body);
            if (event == null || !event.isObject() || !event.path("type").isString())
                throw new ApiFailure(VALIDATION_FAILED);
            billing.receive(event);
        } catch (JacksonException ex) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }
}
