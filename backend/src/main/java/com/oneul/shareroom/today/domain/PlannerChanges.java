package com.oneul.shareroom.today.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.regex.Pattern;

import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

public final class PlannerChanges {
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private PlannerChanges() {}

    public static LocalDate date(String text) {
        if (!DATE.matcher(text).matches() || text.startsWith("0000")) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    public record TaskPlan(String title, LocalDate plannedDate, Instant dueAt, String memo) {}
    public record TaskUpdate(TaskPlan plan, boolean completed, int version) {}
    public record EventPlan(String title, Instant startsAt, Instant endsAt, String memo) {}
    public record EventUpdate(EventPlan plan, int version) {}

    public record TaskPatch(int expectedVersion, Boolean isCompleted, boolean hasMemo, String memo) {}
}
