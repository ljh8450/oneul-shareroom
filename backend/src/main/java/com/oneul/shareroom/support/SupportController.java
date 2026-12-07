package com.oneul.shareroom.support;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.incident.IncidentStore;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class SupportController {
    private final SupportTickets tickets;
    private final SupportDeliveries deliveries;
    private final AutomationRuns runs;

    private final IncidentStore incidents;

    SupportController(SupportTickets tickets, SupportDeliveries deliveries, AutomationRuns runs,
            IncidentStore incidents) {
        this.incidents = incidents;
        this.tickets = tickets;
        this.deliveries = deliveries;
        this.runs = runs;
    }

    @GetMapping("/support/meeting-failures/{requestId}")
    ResponseEntity<IncidentStore.RequestStatus> failureStatus(
            @AuthenticationPrincipal AccountOidcUser user, @PathVariable String requestId) {
        return ok(incidents.meetingFailureStatus(parseUuid(requestId), accountId(user)));
    }

    @GetMapping("/support/tickets")
    ResponseEntity<OpsPage.Page<SupportTickets.Ticket>> mine(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "30") String limit) {
        return ok(tickets.mine(accountId(user), OpsPage.parse(cursor, limit)));
    }

    @PostMapping("/support/tickets")
    ResponseEntity<SupportTickets.Ticket> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var result = tickets.create(accountId(user), parseUuid(key), SupportTickets.parseTicket(body));
        return respond(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.ticket());
    }

    @GetMapping("/operator/tickets")
    ResponseEntity<OpsPage.Page<SupportTickets.Ticket>> tickets(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String status, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        return ok(tickets.list(accountId(user), status == null ? null : enumValue(SupportTickets.TicketStatus.class, status),
                OpsPage.parse(cursor, limit)));
    }

    @GetMapping("/operator/tickets/{ticketId}")
    ResponseEntity<SupportTickets.Ticket> ticket(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String ticketId) {
        return ok(tickets.view(accountId(user), parseUuid(ticketId)));
    }

    @PostMapping("/operator/tickets/{ticketId}/replies")
    ResponseEntity<SupportTickets.Ticket> reply(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        return ok(tickets.reply(accountId(user), parseUuid(ticketId), parseUuid(key), SupportTickets.parseReply(body)));
    }

    @GetMapping("/operator/tickets/{ticketId}/timeline")
    ResponseEntity<SupportDeliveries.Timeline> timeline(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId) {
        return ok(deliveries.timeline(accountId(user), parseUuid(ticketId)));
    }

    @PostMapping("/operator/tickets/{ticketId}/deliveries/{deliveryId}/retry")
    ResponseEntity<SupportDeliveries.Delivery> retryDelivery(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId, @PathVariable String deliveryId, @RequestHeader("Idempotency-Key") String key) {
        return respond(HttpStatus.ACCEPTED, deliveries.retryFromTicket(accountId(user), parseUuid(ticketId),
                parseUuid(deliveryId), parseUuid(key)));
    }

    @GetMapping("/operator/runs")
    ResponseEntity<OpsPage.Page<AutomationRuns.Run>> runs(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String status, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        return ok(runs.list(accountId(user), status == null ? null : enumValue(AutomationRuns.RunStatus.class, status),
                OpsPage.parse(cursor, limit)));
    }

    @GetMapping("/operator/runs/{runId}")
    ResponseEntity<AutomationRuns.RunDetail> run(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String runId) {
        return ok(runs.detail(accountId(user), parseUuid(runId)));
    }

    @PostMapping("/operator/runs/{runId}/retry")
    ResponseEntity<AutomationRuns.Run> retryRun(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String runId, @RequestHeader("Idempotency-Key") String key) {
        return respond(HttpStatus.ACCEPTED, runs.retry(accountId(user), parseUuid(runId), parseUuid(key)));
    }

    @PostMapping("/operator/runs/{runId}/review-requests")
    ResponseEntity<AutomationRuns.Review> requestReview(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String runId, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var result = runs.requestReview(accountId(user), parseUuid(runId), parseUuid(key), AutomationRuns.parseReview(body));
        return respond(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.review());
    }

    @GetMapping("/teams/{teamId}/review-requests")
    ResponseEntity<OpsPage.Page<AutomationRuns.Review>> reviews(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        return ok(runs.reviews(accountId(user), parseUuid(teamId), OpsPage.parse(cursor, limit)));
    }

    @PutMapping("/teams/{teamId}/review-requests/{reviewId}/resolved")
    ResponseEntity<AutomationRuns.Review> resolve(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String reviewId) {
        return ok(runs.resolve(accountId(user), parseUuid(teamId), parseUuid(reviewId)));
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return respond(HttpStatus.OK, body);
    }

    private static <T> ResponseEntity<T> respond(HttpStatus status, T body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }
}
