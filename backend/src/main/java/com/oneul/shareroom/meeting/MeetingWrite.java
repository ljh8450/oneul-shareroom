package com.oneul.shareroom.meeting;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.httpsUrl;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;

record MeetingWrite(String title, Instant startsAt, String callUrl, List<PreparationWrite> preparations) {
    private static final Pattern DATE_TIME = Pattern.compile(
            "(?i)[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})");
    private static final Instant FIRST_UTC_YEAR = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant AFTER_LAST_UTC_YEAR = Instant.parse("+10000-01-01T00:00:00Z");

    static MeetingWrite parse(JsonNode body) {
        requireObjectSize(body, 4);
        return meetingFields(body);
    }

    private static MeetingWrite meetingFields(JsonNode body) {
        String title = requiredText(stringValue(body.path("title")), 120);
        Instant startsAt = timestamp(body.path("startsAt"));
        String callUrl = callUrl(body.path("callUrl"));
        JsonNode items = body.path("preparations");
        if (!items.isArray() || items.size() > 30) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var preparations = new ArrayList<PreparationWrite>(items.size());
        for (JsonNode item : items) {
            preparations.add(preparation(item));
        }
        return new MeetingWrite(title, startsAt, callUrl, List.copyOf(preparations));
    }

    static ScheduleWrite parseSchedule(JsonNode body) {
        requireObjectSize(body, 3);
        return new ScheduleWrite(timestamp(body.path("startsAt")), callUrl(body.path("callUrl")),
                expectedVersion(body));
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

    private static int expectedVersion(JsonNode body) {
        JsonNode version = body.path("expectedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 1) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return version.asInt();
    }

    private static PreparationWrite preparation(JsonNode item) {
        requireObjectSize(item, 4);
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

    private static Instant timestamp(JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        String text = stringValue(value);
        if (!DATE_TIME.matcher(text).matches()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        try {
            Instant instant = OffsetDateTime.parse(text).toInstant();
            if (instant.isBefore(FIRST_UTC_YEAR) || !instant.isBefore(AFTER_LAST_UTC_YEAR)) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
            return instant.truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private static String callUrl(JsonNode value) {
        return value.isNull() ? null : httpsUrl(stringValue(value));
    }

    enum DueKind { MEETING_START, FIXED }

    record PreparationWrite(String title, UUID assigneeMembershipId, DueKind dueKind, Instant fixedDueAt) {
    }

    record ScheduleWrite(Instant startsAt, String callUrl, int expectedVersion) {
    }

    record FinalizeWrite(int expectedVersion, String summary, MeetingWrite nextMeeting, List<UUID> materialIds) {
    }
}
