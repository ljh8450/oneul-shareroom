package com.oneul.shareroom.support.application;

import java.time.Clock;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.support.OperatorScope;
import com.oneul.shareroom.support.OpsPage;
import com.oneul.shareroom.support.domain.Ticket;
import com.oneul.shareroom.support.domain.Ticket.ReplyWrite;
import com.oneul.shareroom.support.domain.Ticket.Status;
import com.oneul.shareroom.support.domain.Ticket.TicketWrite;
import com.oneul.shareroom.support.infrastructure.TicketRepository;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Service
public class SupportTickets {
    private final TicketRepository repository;
    private final TeamService teams;
    private final OperatorScope operators;
    private final WriteRequests writes;
    private final ObjectMapper json;
    private final Clock clock;

    SupportTickets(TicketRepository repository, TeamService teams, OperatorScope operators, WriteRequests writes,
            ObjectMapper json, Clock clock) {
        this.repository = repository;
        this.teams = teams;
        this.operators = operators;
        this.writes = writes;
        this.json = json;
        this.clock = clock;
    }

    @Transactional
    public Created create(UUID actor, UUID key, TicketWrite request) {
        UUID membership = request.teamId() == null ? null : teams.lockForMember(request.teamId(), actor);
        UUID id = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "createSupportTicket", key, json.writeValueAsString(request), id);
        if (previous.isPresent()) return new Created(repository.find(previous.get()), false);
        if (request.meetingId() != null && !repository.meetingVisible(request.teamId(), request.meetingId())) {
            throw new ApiFailure(NOT_FOUND);
        }
        repository.insert(id, actor, membership, request, clock.instant());
        return new Created(repository.find(id), true);
    }

    public OpsPage.Page<Ticket> mine(UUID actor, OpsPage page) {
        return repository.mine(actor, page);
    }

    public OpsPage.Page<Ticket> list(UUID actor, boolean master, Status status, Ticket.Category category,
            Ticket.Scope scope, OpsPage page) {
        if (!master) operators.requireOperator(actor);
        return repository.list(actor, master, status, category, scope, page);
    }

    @Transactional
    public Ticket view(UUID actor, boolean master, UUID id) {
        var ticket = forOperator(actor, id, false, master);
        operators.audit(ticket.teamId(), actor, id, null, "TICKET_VIEWED");
        return ticket;
    }

    @Transactional
    public Ticket reply(UUID actor, boolean master, UUID id, UUID key, ReplyWrite request) {
        var ticket = forOperator(actor, id, true, master);
        UUID replyId = UUID.randomUUID();
        var previous = writes.claimSingle(actor, "replyToSupportTicket", key, id + "/" + json.writeValueAsString(request), replyId);
        if (previous.isPresent()) return ticket;
        ticket.requireReplyAllowed();
        repository.insertReply(replyId, id, actor, request, clock.instant());
        operators.audit(ticket.teamId(), actor, id, null, request.close() ? "CLOSED" : "REPLIED");
        return repository.find(id);
    }

    public Ticket forOperator(UUID actor, UUID id, boolean lock) {
        return forOperator(actor, id, lock, false);
    }

    private Ticket forOperator(UUID actor, UUID id, boolean lock, boolean master) {
        if (!master) operators.requireOperator(actor);
        UUID team = repository.teamOf(id);
        if (team != null) operators.requireTeam(actor, team);
        else if (!master) throw new ApiFailure(NOT_FOUND);
        if (lock) repository.lock(id);
        return repository.find(id);
    }

    public record Created(Ticket ticket, boolean created) {}
}
