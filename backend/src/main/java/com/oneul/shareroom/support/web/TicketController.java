package com.oneul.shareroom.support.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.support.OpsPage;
import com.oneul.shareroom.support.OperatorScope;
import com.oneul.shareroom.support.application.SupportTickets;
import com.oneul.shareroom.support.domain.Ticket;
import com.oneul.shareroom.support.domain.Ticket.Category;
import com.oneul.shareroom.support.domain.Ticket.ReplyWrite;
import com.oneul.shareroom.support.domain.Ticket.Status;
import com.oneul.shareroom.support.domain.Ticket.TicketWrite;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class TicketController {
    private final SupportTickets tickets;

    private final OperatorScope operators;

    TicketController(SupportTickets tickets, OperatorScope operators) {
        this.operators = operators;
        this.tickets = tickets;
    }

    @GetMapping("/support/tickets")
    ResponseEntity<OpsPage.Page<Ticket>> mine(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "30") String limit) {
        return ok(tickets.mine(accountId(user), OpsPage.parse(cursor, limit)));
    }

    @PostMapping("/support/tickets")
    ResponseEntity<Ticket> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var result = tickets.create(accountId(user), parseUuid(key), parseTicket(body));
        return respond(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.ticket());
    }

    @GetMapping("/operator/tickets")
    ResponseEntity<OpsPage.Page<Ticket>> tickets(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String category, @RequestParam(required = false) String scope,
            @RequestParam(required = false) String status, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        return ok(tickets.list(accountId(user), operators.isMaster(user), status == null ? null : enumValue(Status.class, status),
                category == null ? null : enumValue(Category.class, category),
                scope == null ? null : enumValue(Ticket.Scope.class, scope),
                OpsPage.parse(cursor, limit)));
    }

    @GetMapping("/operator/tickets/{ticketId}")
    ResponseEntity<Ticket> ticket(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String ticketId) {
        return ok(tickets.view(accountId(user), operators.isMaster(user), parseUuid(ticketId)));
    }

    @PostMapping("/operator/tickets/{ticketId}/replies")
    ResponseEntity<Ticket> reply(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String ticketId, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        return ok(tickets.reply(accountId(user), operators.isMaster(user), parseUuid(ticketId), parseUuid(key), parseReply(body)));
    }

    private static TicketWrite parseTicket(JsonNode body) {
        requireObjectSize(body, 5);
        var meeting = body.path("meetingId");
        boolean general = body.path("teamId").isNull();
        if (general && !meeting.isNull()) throw new ApiFailure(VALIDATION_FAILED);
        return new TicketWrite(general ? null : parseUuid(stringValue(body.path("teamId"))),
                meeting.isNull() ? null : parseUuid(stringValue(meeting)),
                enumValue(Category.class, stringValue(body.path("category"))),
                requiredText(stringValue(body.path("title")), 120), requiredText(stringValue(body.path("body")), 4000));
    }

    private static ReplyWrite parseReply(JsonNode body) {
        requireObjectSize(body, 2);
        var close = body.path("close");
        if (!close.isBoolean()) throw new ApiFailure(VALIDATION_FAILED);
        return new ReplyWrite(requiredText(stringValue(body.path("body")), 4000), close.asBoolean());
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return respond(HttpStatus.OK, body);
    }

    private static <T> ResponseEntity<T> respond(HttpStatus status, T body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }
}
