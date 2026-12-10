package com.oneul.shareroom.entitlement.application;

import java.time.Instant;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.domain.TeamEntitlement.*;
import com.oneul.shareroom.entitlement.infrastructure.EntitlementRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.ENTITLEMENT_REQUIRED;

@Service
public class TeamEntitlements {
    private final EntitlementRepository repository;

    TeamEntitlements(EntitlementRepository repository) {
        this.repository = repository;
    }

    public View current(UUID teamId) {
        return repository.current(teamId);
    }

    public Settings configured(UUID teamId) {
        return repository.configured(teamId);
    }

    @Transactional
    public View apply(UUID teamId, UUID actor, Settings request) {
        return apply(teamId, actor, null, request);
    }

    @Transactional
    public View applyBilling(UUID teamId, String eventId, Instant paidUntil) {
        return apply(teamId, null, eventId, new Settings(Plan.PAID, paidUntil, null, true, true, true, null));
    }

    private View apply(UUID teamId, UUID actor, String billingEventId, Settings request) {
        repository.lockTeam(teamId);
        var previous = configured(teamId);
        if (request.metricsEnabled() == null) request = new Settings(request.plan(), request.validUntil(), request.historyDepth(),
                request.searchEnabled(), request.versionHistoryEnabled(), request.auditHistoryEnabled(), previous.metricsEnabled());
        if (previous.equals(request)) return current(teamId);
        repository.saveChange(teamId, actor, billingEventId, previous, request);
        return current(teamId);
    }

    public void requireMeeting(UUID teamId, UUID meetingId) {
        repository.requireMeeting(teamId, meetingId);
    }

    public void requireSearch(UUID teamId) {
        if (!current(teamId).searchEnabled()) throw new ApiFailure(ENTITLEMENT_REQUIRED);
    }
}
