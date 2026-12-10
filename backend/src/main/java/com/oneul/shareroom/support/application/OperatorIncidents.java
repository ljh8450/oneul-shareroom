package com.oneul.shareroom.support.application;

import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.support.OpsPage;
import com.oneul.shareroom.incident.IncidentAccess;
import com.oneul.shareroom.incident.IncidentData;
import com.oneul.shareroom.incident.IncidentStore;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OperatorIncidents {
    private final SupportTickets tickets;
    private final IncidentStore incidents;
    private final IncidentAccess access;
    private final IncidentData.Environment environment;

    OperatorIncidents(SupportTickets tickets, IncidentStore incidents, IncidentAccess access,
            @Value("${shareroom.incident.environment:LOCAL}") IncidentData.Environment environment) {
        this.tickets = tickets;
        this.incidents = incidents;
        this.access = access;
        this.environment = environment;
    }

    @Transactional
    public TicketIncident ticket(UUID actor, UUID id) {
        tickets.forOperator(actor, id, false);
        return new TicketIncident(incidents.forTicket(id));
    }

    @Transactional
    public TicketIncident promote(UUID actor, UUID id, IncidentData.Classification classification) {
        tickets.forOperator(actor, id, true);
        return new TicketIncident(incidents.promote(environment, id, actor, classification));
    }

    @Transactional
    public OpsPage.Page<IncidentData.View> list(UUID actor, OpsPage page) {
        access.requireManager(actor);
        return page.page(incidents.list(page.before(), page.beforeId(), page.limit() + 1),
                IncidentData.View::detectedAt, IncidentData.View::id);
    }

    @Transactional
    public Detail byReference(UUID actor, UUID request) {
        access.requireManager(actor);
        UUID incident = incidents.incidentForReference(request);
        return new Detail(incidents.get(incident), incidents.history(incident));
    }

    @Transactional
    public Detail detail(UUID actor, UUID id) {
        access.requireManager(actor);
        return new Detail(incidents.get(id), incidents.history(id));
    }

    @Transactional
    public IncidentData.View retry(UUID actor, UUID id) {
        access.requireManager(actor);
        return incidents.recheckOrRetry(id, actor);
    }

    @Transactional
    public IncidentData.View recover(UUID actor, UUID id) {
        access.requireManager(actor);
        return incidents.recover(id, actor);
    }

    public record TicketIncident(IncidentData.View incident) {}
    public record Detail(IncidentData.View incident, List<IncidentData.Action> actions) {}
}
