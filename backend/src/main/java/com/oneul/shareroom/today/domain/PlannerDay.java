package com.oneul.shareroom.today.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

public record PlannerDay(LocalDate date, String timeZone, List<TodayMeeting> meetings, List<PersonalTask> tasks,
        List<Event> events, List<PersonalTask> unplannedTasks, Progress progress, String unplannedNextCursor) {

    public record CalendarDay(LocalDate date, long count, String firstTitle) {}

    public record Dashboard(UUID viewer, String period, LocalDate start, LocalDate end, List<DayStats> days) {}

    public record DayStats(LocalDate date, long total, long done, long schedules, String firstTitle,
                           long routineCompleted, long focusSeconds, ReflectionPreview reflection) {}

    public record ReflectionPreview(String note, Instant updatedAt) {}

    public record UnplannedPage(List<PersonalTask> items, String nextCursor) {}

    public record Progress(int total, long done) {}

    public enum TaskState { OPEN, DONE }

    public record TaskList(List<PersonalTask> items, UUID nextCursor) {}

    public record TodayMeeting(UUID id, UUID teamId, String title, Instant startsAt) {
    }

    public record PersonalTask(UUID id, String title, LocalDate plannedDate, LocalDate capturedDate, Instant dueAt, Instant completedAt,
            String memo, int version, TaskSource source) {
    }

    public record TaskSource(UUID teamId, UUID meetingId, UUID preparationId, String meetingStatus) {
    }

    public record Event(UUID id, String title, Instant startsAt, Instant endsAt, String memo, int version) {}
}
