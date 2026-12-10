package com.oneul.shareroom.support.web;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.support.OpsPage;
import com.oneul.shareroom.support.application.OperatorIncidents;
import com.oneul.shareroom.incident.IncidentData;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/operator")
class IncidentController {
    private final OperatorIncidents incidents;

    IncidentController(OperatorIncidents incidents) {
        this.incidents = incidents;
    }

    @GetMapping("/tickets/{ticketId}/incident")
    ResponseEntity<OperatorIncidents.TicketIncident> ticket(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId) {
        return respond(HttpStatus.OK, incidents.ticket(accountId(user), parseUuid(ticketId)));
    }

    @PostMapping("/tickets/{ticketId}/incident")
    ResponseEntity<OperatorIncidents.TicketIncident> promote(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId, @RequestBody JsonNode body) {
        requireObjectSize(body, 3);
        var classification = new IncidentData.Classification(enumValue(IncidentData.Kind.class, stringValue(body.path("kind"))),
                enumValue(IncidentData.Component.class, stringValue(body.path("component"))),
                enumValue(IncidentData.Impact.class, stringValue(body.path("impact"))));
        return respond(HttpStatus.ACCEPTED, incidents.promote(accountId(user), parseUuid(ticketId), classification));
    }

    @GetMapping("/incidents")
    ResponseEntity<OpsPage.Page<IncidentData.View>> list(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "30") String limit) {
        return respond(HttpStatus.OK, incidents.list(accountId(user), OpsPage.parse(cursor, limit)));
    }

    @GetMapping("/incidents/by-request/{requestId}")
    ResponseEntity<OperatorIncidents.Detail> byRequest(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String requestId) {
        return respond(HttpStatus.OK, incidents.byReference(accountId(user), parseUuid(requestId)));
    }

    @GetMapping("/incidents/{incidentId}")
    ResponseEntity<OperatorIncidents.Detail> detail(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String incidentId) {
        return respond(HttpStatus.OK, incidents.detail(accountId(user), parseUuid(incidentId)));
    }

    @PostMapping("/incidents/{incidentId}/retry")
    ResponseEntity<IncidentData.View> retry(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String incidentId) {
        return respond(HttpStatus.ACCEPTED, incidents.retry(accountId(user), parseUuid(incidentId)));
    }

    @PutMapping("/incidents/{incidentId}/recovered")
    ResponseEntity<IncidentData.View> recover(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String incidentId) {
        return respond(HttpStatus.OK, incidents.recover(accountId(user), parseUuid(incidentId)));
    }

    private static <T> ResponseEntity<T> respond(HttpStatus status, T body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }
}
