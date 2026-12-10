package com.oneul.shareroom.meeting.domain;

import java.time.Instant;
import java.util.UUID;

import com.oneul.shareroom.meeting.domain.MeetingWrite.DueKind;

public record Meeting(UUID id, UUID teamId, String title, Instant startsAt, String callUrl, Status status,
        String summary, Instant completedAt, UUID previousMeetingId, UUID nextMeetingId, int version) {
    public enum Status {
        UNSCHEDULED, SCHEDULED, COMPLETED, CANCELED;

        public boolean isOpen() {
            return this == UNSCHEDULED || this == SCHEDULED;
        }
    }

    public record Preparation(UUID id, String title, UUID assigneeMembershipId, DueKind dueKind, Instant fixedDueAt,
            Instant dueAt, int version) {
    }
}
