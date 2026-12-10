package com.oneul.shareroom.entitlement.application;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.entitlement.infrastructure.UsageRepository;
import com.oneul.shareroom.entitlement.infrastructure.UsageRepository.Count;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

@Service
public class UsageMetrics {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final UsageRepository usage;
    private final TeamService teams;
    private final TeamEntitlements entitlements;
    private final Clock clock;

    UsageMetrics(UsageRepository usage, TeamService teams, TeamEntitlements entitlements, Clock clock) {
        this.usage = usage;
        this.teams = teams;
        this.entitlements = entitlements;
        this.clock = clock;
    }

    @Transactional
    public void record(UUID actor, Event request) {
        if (request.teamId() == null) {
            // A Today navigation counts once in each joined team that enabled pilot metrics.
            usage.recordToday(actor, request.eventId(), today());
            return;
        }
        teams.lockForMember(request.teamId(), actor);
        if (request.meetingId() != null) entitlements.requireMeeting(request.teamId(), request.meetingId());
        insert(request.teamId(), request.kind().name(), request.eventId());
    }

    public void finalized(UUID teamId, UUID meetingId) {
        insert(teamId, "MEETING_FINALIZED", meetingId);
    }

    public void captured(UUID teamId, UUID taskId) {
        insert(teamId, "PREPARATION_CAPTURED", taskId);
    }

    public void materialsReused(UUID teamId, UUID destinationMeetingId, List<UUID> materialIds) {
        if (materialIds.isEmpty()) return;
        var date = today();
        var rows = materialIds.stream().map(id -> {
            var eventId = UUID.nameUUIDFromBytes((destinationMeetingId + "/" + id).getBytes(StandardCharsets.UTF_8));
            return new Object[] { eventId, date, teamId };
        }).toList();
        usage.recordReused(rows);
    }

    private void insert(UUID teamId, String kind, UUID eventId) {
        usage.insert(teamId, kind, eventId, today());
    }

    public Report report(UUID operatorId, UUID teamId, LocalDate from, LocalDate to) {
        return new Report(usage.counts(operatorId, teamId, from, to));
    }

    public LocalDate today() { return LocalDate.ofInstant(clock.instant(), SEOUL); }

    public static Event parse(JsonNode body) {
        requireObjectSize(body, 4);
        var result = new Event(parseUuid(stringValue(body.path("eventId"))),
                enumValue(ClientKind.class, stringValue(body.path("kind"))), nullableId(body.path("teamId")),
                nullableId(body.path("meetingId")));
        if (result.kind() == ClientKind.TODAY_OPENED ? result.meetingId() != null
                : result.teamId() == null || (result.kind() == ClientKind.PREPARATION_STARTED && result.meetingId() == null)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return result;
    }

    private static UUID nullableId(JsonNode node) { return node.isNull() ? null : parseUuid(stringValue(node)); }

    public enum ClientKind { TODAY_OPENED, SOURCE_OPENED, PREPARATION_STARTED }
    public record Event(UUID eventId, ClientKind kind, UUID teamId, UUID meetingId) {}
    public record Report(List<Count> items) {}
}
