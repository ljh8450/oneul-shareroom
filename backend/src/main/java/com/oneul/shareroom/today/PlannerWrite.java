package com.oneul.shareroom.today;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.api.ApiRequest.timestamp;

final class PlannerWrite {
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private PlannerWrite() {
    }

    static LocalDate date(String text) {
        if (!DATE.matcher(text).matches() || text.startsWith("0000")) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    static int positiveInteger(String text) {
        try {
            int number = Integer.parseInt(text);
            if (number > 0) {
                return number;
            }
        } catch (NumberFormatException invalid) {
            // The API uses the same error for out-of-range and malformed parameters.
        }
        throw new ApiFailure(VALIDATION_FAILED);
    }

    static TaskPlan task(JsonNode body) {
        requireObjectSize(body, 4);
        return taskFields(body);
    }

    static TaskUpdate taskUpdate(JsonNode body) {
        requireObjectSize(body, 6);
        if (!body.path("isCompleted").isBoolean()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new TaskUpdate(taskFields(body), body.path("isCompleted").asBoolean(), expectedVersion(body));
    }

    private static TaskPlan taskFields(JsonNode body) {
        JsonNode planned = body.path("plannedDate");
        return new TaskPlan(title(body), planned.isNull() ? null : date(stringValue(planned)),
                timestamp(body.path("dueAt")), memo(body));
    }

    static EventPlan event(JsonNode body) {
        requireObjectSize(body, 4);
        return eventFields(body);
    }

    static EventUpdate eventUpdate(JsonNode body) {
        requireObjectSize(body, 5);
        return new EventUpdate(eventFields(body), expectedVersion(body));
    }

    private static EventPlan eventFields(JsonNode body) {
        Instant starts = timestamp(body.path("startsAt"));
        Instant ends = timestamp(body.path("endsAt"));
        if (starts == null || (ends != null && !ends.isAfter(starts))) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new EventPlan(title(body), starts, ends, memo(body));
    }

    private static String title(JsonNode body) {
        return requiredText(stringValue(body.path("title")), 120);
    }

    private static String memo(JsonNode body) {
        JsonNode memo = body.path("memo");
        return memo.isNull() ? null : boundedText(stringValue(memo), 1000);
    }

    record TaskPlan(String title, LocalDate plannedDate, Instant dueAt, String memo) {}
    record TaskUpdate(TaskPlan plan, boolean completed, int version) {}
    record EventPlan(String title, Instant startsAt, Instant endsAt, String memo) {}
    record EventUpdate(EventPlan plan, int version) {}
}
