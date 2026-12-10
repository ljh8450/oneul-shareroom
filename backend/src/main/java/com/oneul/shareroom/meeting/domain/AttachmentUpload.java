package com.oneul.shareroom.meeting.domain;

import java.time.Instant;
import java.util.UUID;

public record AttachmentUpload(Scope scope, UUID meetingId, Kind kind,
        String name, String contentType, byte[] bytes, String checksum) {
    public enum Scope { PRIVATE, MEETING }
    public enum Kind { ATTACHMENT, CAPTURE }
    public record Info(UUID id, UUID rootFileId, int version, String name, String contentType, int size,
            Scope scope, UUID meetingId, Kind kind, UUID sourceFileId, Instant createdAt, boolean canManage, boolean latest) {}
}
