package com.oneul.shareroom.meeting.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record MeetingWrite(String title, Instant startsAt, String callUrl, List<PreparationWrite> preparations,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        boolean startNow) {
    public MeetingWrite resolveStart(Instant now) {
        return startNow ? new MeetingWrite(title, now, callUrl, preparations, false) : this;
    }

    public enum DueKind { MEETING_START, FIXED }

    public record PreparationWrite(String title, UUID assigneeMembershipId, DueKind dueKind, Instant fixedDueAt) {
    }

    public record PreparationUpdate(int expectedVersion, PreparationWrite fields) {}

    public record ScheduleWrite(Instant startsAt, String callUrl, int expectedVersion, boolean startNow) {
    }

    public record FinalizeWrite(int expectedVersion, String summary, MeetingWrite nextMeeting, List<UUID> materialIds) {
    }
}
