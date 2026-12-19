package com.oneul.shareroom.meeting.web;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.MeetingWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.DueKind;
import com.oneul.shareroom.meeting.domain.MeetingWrite.FinalizeWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.PreparationUpdate;
import com.oneul.shareroom.meeting.domain.MeetingWrite.PreparationWrite;
import com.oneul.shareroom.meeting.domain.MeetingWrite.ScheduleWrite;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.httpsUrl;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.api.ApiRequest.timestamp;

final class MeetingInputs {
    private MeetingInputs() {}

    static MeetingWrite parse(JsonNode body) {
        requireObjectSize(body, 4);
        return meetingFields(body);
    }

    private static MeetingWrite meetingFields(JsonNode body) {
        String title = requiredText(stringValue(body.path("title")), 120);
        boolean now = startNow(body);
        Instant startsAt = now ? null : timestamp(body.path("startsAt"));
        String callUrl = callUrl(body.path("callUrl"));
        JsonNode items = body.path("preparations");
        if (!items.isArray() || items.size() > 30) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var preparations = new ArrayList<PreparationWrite>(items.size());
        for (JsonNode item : items) {
            preparations.add(parsePreparation(item));
        }
        return new MeetingWrite(title, startsAt, callUrl, List.copyOf(preparations), now);
    }

    private static boolean startNow(JsonNode body) {
        return body.path("startsAt").isString() && "NOW".equals(body.path("startsAt").asString());
    }

    static ScheduleWrite parseSchedule(JsonNode body) {
        requireObjectSize(body, 3);
        return new ScheduleWrite(startNow(body) ? null : timestamp(body.path("startsAt")), callUrl(body.path("callUrl")),
                expectedVersion(body), startNow(body));
    }

    static int parseCancelVersion(JsonNode body) {
        requireObjectSize(body, 1);
        return expectedVersion(body);
    }

    static FinalizeWrite parseFinalize(JsonNode body) {
        requireObjectSize(body, 3);
        int version = expectedVersion(body);
        String summary = requiredText(stringValue(body.path("summary")), 4000);
        JsonNode next = body.path("nextMeeting");
        requireObjectSize(next, 5);
        MeetingWrite meeting = meetingFields(next);

        JsonNode ids = next.path("materialIds");
        if (!ids.isArray() || ids.size() > 30) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var materialIds = new ArrayList<UUID>(ids.size());
        for (JsonNode id : ids) {
            materialIds.add(parseUuid(stringValue(id)));
        }
        if (new HashSet<>(materialIds).size() != materialIds.size()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new FinalizeWrite(version, summary, meeting, List.copyOf(materialIds));
    }

    static PreparationWrite parsePreparation(JsonNode item) {
        requireObjectSize(item, 4);
        return preparationFields(item);
    }

    static PreparationUpdate parsePreparationUpdate(JsonNode item) {
        requireObjectSize(item, 5);
        return new PreparationUpdate(expectedVersion(item), preparationFields(item));
    }

    private static PreparationWrite preparationFields(JsonNode item) {
        String title = requiredText(stringValue(item.path("title")), 120);
        JsonNode assignee = item.path("assigneeMembershipId");
        UUID assigneeId = assignee.isNull() ? null : parseUuid(stringValue(assignee));
        DueKind dueKind = switch (stringValue(item.path("dueKind"))) {
            case "MEETING_START" -> DueKind.MEETING_START;
            case "FIXED" -> DueKind.FIXED;
            default -> throw new ApiFailure(VALIDATION_FAILED);
        };
        Instant fixedDueAt = timestamp(item.path("fixedDueAt"));
        if ((dueKind == DueKind.FIXED) != (fixedDueAt != null)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new PreparationWrite(title, assigneeId, dueKind, fixedDueAt);
    }

    private static String callUrl(JsonNode value) {
        return value.isNull() ? null : httpsUrl(stringValue(value));
    }
}
