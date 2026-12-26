package com.oneul.shareroom.meeting.domain;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

public record AttachmentUpload(Target target, Kind kind,
        String name, String contentType, byte[] bytes, String checksum) {
    public enum Scope { PRIVATE, TEAM, MEETING }
    public enum Kind { ATTACHMENT, CAPTURE }

    // A meeting determines its own team. Only standalone team files specify teamId.
    public record Target(UUID teamId, UUID meetingId, UUID preparationId, UUID goalId) {
        public Target {
            if ((teamId != null && meetingId != null) || (preparationId != null && meetingId == null)
                    || (goalId != null && teamId == null)) throw new ApiFailure(VALIDATION_FAILED);
        }

        public Scope scope() {
            return teamId != null ? Scope.TEAM : meetingId != null ? Scope.MEETING : Scope.PRIVATE;
        }

        public boolean task() {
            return preparationId != null || goalId != null;
        }
    }

    public record Info(UUID id, UUID rootFileId, int version, String name, String contentType, int size,
            Scope scope, UUID meetingId, Kind kind, UUID sourceFileId, Instant createdAt, boolean canManage, boolean latest,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID preparationId,
            @JsonInclude(JsonInclude.Include.NON_NULL) UUID goalId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String taskTitle,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean canRevise) {}

    public record TaskPage(List<Info> items, String nextCursor, boolean canUpload) {}
}
