package com.oneul.shareroom.support.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.SUPPORT_TICKET_CLOSED;

public record Ticket(UUID id, @JsonIgnore UUID requesterId, UUID teamId, UUID meetingId,
        Category category, String title, String body, Status status, List<Reply> replies, Instant createdAt) {
    public enum Category { PUSH_MISSING, SCHEDULE, ACCESS, OTHER }
    public enum Scope { GENERAL, TEAM }
    public enum Status { OPEN, IN_PROGRESS, CLOSED }
    public record Reply(String body, Instant repliedAt) {}
    public record TicketWrite(UUID teamId, UUID meetingId, Category category, String title, String body) {}
    public record ReplyWrite(String body, boolean close) {}

    public void requireReplyAllowed() {
        if (status == Status.CLOSED || replies.size() >= 100) throw new ApiFailure(SUPPORT_TICKET_CLOSED);
    }
}
