package com.oneul.shareroom.meeting.domain;

import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
public final class MeetingDraftWrite {
    private MeetingDraftWrite() {}

    public static void validateInterview(Kind kind, Interview interview) {
        if ((kind == Kind.PRESENTATION) != (interview != null)) throw new ApiFailure(VALIDATION_FAILED);
    }

    public enum Kind { AGENDA, PRESENTATION }
    public enum Purpose { STUDY, PROJECT }
    public enum Role { FACILITATOR, PRESENTER }
    public record Interview(Role role, String topic, String message, String evidence) {}
    public record SourceSelection(UUID templateVersionId, List<UUID> materialIds, List<UUID> fileIds) {}
    public record Block(String title, String body, String speakerNotes) {}
    public record Content(List<Block> blocks, Interview interview) {}
    public record Create(Kind kind, Purpose purpose, String title, SourceSelection sources, Interview interview) {}
    public record Update(String title, Content content, SourceSelection sources, int expectedVersion) {}
}
