package com.oneul.shareroom.meeting;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requiredText;

record MeetingWrite(String title, Instant startsAt, String callUrl, List<PreparationWrite> preparations) {
    private static final Pattern DATE_TIME = Pattern.compile(
            "(?i)[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})");
    private static final Instant FIRST_UTC_YEAR = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant AFTER_LAST_UTC_YEAR = Instant.parse("+10000-01-01T00:00:00Z");

    static MeetingWrite parse(JsonNode body) {
        requireObjectSize(body, 4);
        String title = requiredText(string(body.path("title")), 120);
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

    private static int expectedVersion(JsonNode body) {
        JsonNode version = body.path("expectedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 1) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return version.asInt();
    }

    private static PreparationWrite preparation(JsonNode item) {
        requireObjectSize(item, 4);
        String title = requiredText(string(item.path("title")), 120);
        JsonNode assignee = item.path("assigneeMembershipId");
        UUID assigneeId = assignee.isNull() ? null : parseUuid(string(assignee));
        DueKind dueKind = switch (string(item.path("dueKind"))) {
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

    private static void requireObjectSize(JsonNode body, int fields) {
        if (body == null || !body.isObject() || body.size() != fields) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private static String string(JsonNode value) {
        if (!value.isString()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return value.asString();
    }

    private static Instant timestamp(JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        String text = string(value);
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
        if (value.isNull()) {
            return null;
        }
        String text = string(value);
        if (text.codePointCount(0, text.length()) > 2048 || !text.startsWith("https://")
                || text.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() > 65535) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return text;
    }

    enum DueKind { MEETING_START, FIXED }

    record PreparationWrite(String title, UUID assigneeMembershipId, DueKind dueKind, Instant fixedDueAt) {
    }

    record ScheduleWrite(Instant startsAt, String callUrl, int expectedVersion) {
    }
}
