package com.oneul.shareroom.entitlement.domain;

import java.time.Instant;
import java.util.UUID;

public final class TeamEntitlement {
    private TeamEntitlement() {}

    public enum Plan { FREE, PAID, PILOT }
    public record Settings(Plan plan, Instant validUntil, Integer historyDepth, boolean searchEnabled,
            boolean versionHistoryEnabled, boolean auditHistoryEnabled, Boolean metricsEnabled) {}
    public record View(UUID teamId, Plan plan, Plan configuredPlan, Instant validUntil, boolean expired,
            Integer historyDepth, boolean searchEnabled, boolean versionHistoryEnabled, boolean auditHistoryEnabled,
            boolean metricsEnabled) {}
    public record Change(UUID id, String kind, String actorName, Instant occurredAt, UUID actorMembershipId, UUID meetingId,
            Settings before, Settings after,
            String previousName, String newName) {}
}
