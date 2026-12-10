package com.oneul.shareroom.meeting.domain;

import java.util.UUID;

public record Material(UUID id, String title, Kind kind, String url, UUID sourceMeetingId, String sourceMeetingTitle,
        String authorDisplayName) {
    public enum Kind { TEMPLATE, DECISION, REFERENCE }

    public record MaterialWrite(String title, Kind kind, String url) {
    }
}
