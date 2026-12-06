package com.oneul.shareroom.incident;

import java.time.Instant;
import java.util.UUID;

public final class IncidentData {
    private IncidentData() {}

    public enum Environment { LOCAL, PILOT, PRODUCTION }
    public enum Kind { UNAVAILABLE, REQUEST_FAILURE, DELIVERY_DELAY, WORKFLOW_FAILURE }
    public enum Component { WEB, ACCOUNT, MEETING, PUSH }
    public enum Impact { SINGLE_CASE, PARTIAL, SERVICE_WIDE }
    public enum State { READY, CREATING, CHECK, CHECKING, LINKED, BLOCKED, MANUAL }

    public record Classification(Kind kind, Component component, Impact impact) {}
    public record View(UUID id, Environment environment, Kind kind, Component component, Impact impact,
            Instant detectedAt, Instant recoveredAt, State state, int attemptCount, Long githubNumber,
            String githubUrl, String errorCode) {}
    public record Action(String action, Instant at, String errorCode) {}
    public record Observation(UUID episodeId, Instant at, boolean recovered) {}
    record Claim(View incident, UUID token, Instant firstAttemptAt, int checks) {
        boolean reconciling() { return incident.state() == State.CHECKING; }
    }
}
