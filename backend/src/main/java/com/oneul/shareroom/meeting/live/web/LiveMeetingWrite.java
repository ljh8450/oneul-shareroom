package com.oneul.shareroom.meeting.live.web;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.live.application.FeedbackTransfers;
import com.oneul.shareroom.meeting.live.application.MeetingConversation;
import com.oneul.shareroom.meeting.live.application.PresentationStages;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;

final class LiveMeetingWrite {
    private LiveMeetingWrite() {}

    static PresentationStages.Change stage(JsonNode body) {
        requireObjectSize(body, 6);
        return new PresentationStages.Change(enumValue(PresentationStages.Status.class, stringValue(body.path("status"))),
                enumValue(PresentationStages.Mode.class, stringValue(body.path("mode"))), id(body.path("materialId")),
                positive(body.path("materialVersion")), positive(body.path("slideIndex")), expectedVersion(body));
    }

    static MeetingConversation.FeedbackWrite feedback(JsonNode body) {
        requireObjectSize(body, 3);
        return new MeetingConversation.FeedbackWrite(
                enumValue(MeetingConversation.FeedbackKind.class, stringValue(body.path("kind"))),
                requiredText(stringValue(body.path("body")), 4000), anchor(body.path("anchor")));
    }

    static MeetingConversation.FeedbackUpdate feedbackUpdate(JsonNode body) {
        if (body == null || !body.isObject() || !Set.of("body", "status", "expectedVersion").containsAll(body.propertyNames())
                || (!body.has("body") && !body.has("status"))) throw new ApiFailure(VALIDATION_FAILED);
        String text = body.has("body") ? requiredText(stringValue(body.path("body")), 4000) : null;
        var status = body.has("status") ? enumValue(MeetingConversation.FeedbackStatus.class, stringValue(body.path("status"))) : null;
        return new MeetingConversation.FeedbackUpdate(text, status, expectedVersion(body));
    }

    static FeedbackTransfers.Request transfer(JsonNode body) {
        requireObjectSize(body, 3);
        var items = body.path("feedbackIds");
        if (!items.isArray() || items.isEmpty() || items.size() > 30) throw new ApiFailure(VALIDATION_FAILED);
        var ids = new HashSet<UUID>();
        for (JsonNode item : items) {
            if (!ids.add(parseUuid(stringValue(item)))) throw new ApiFailure(VALIDATION_FAILED);
        }
        return new FeedbackTransfers.Request(ids.stream().sorted().toList(),
                enumValue(FeedbackTransfers.Target.class, stringValue(body.path("target"))), id(body.path("targetMeetingId")));
    }

    static long before(String cursor) {
        return cursor == null ? Long.MAX_VALUE : sequence(cursor);
    }

    static long after(String after) {
        return after == null ? 0 : sequence(after);
    }

    private static long sequence(String cursor) {
        try {
            long value = Long.parseLong(cursor);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) {
        }
        throw new ApiFailure(VALIDATION_FAILED);
    }

    private static MeetingConversation.Anchor anchor(JsonNode anchor) {
        requireObjectSize(anchor, 8);
        var kind = enumValue(MeetingConversation.AnchorKind.class, stringValue(anchor.path("kind")));
        var ref = id(anchor.path("referenceId"));
        var versionId = id(anchor.path("versionId"));
        Integer version = positive(anchor.path("sourceVersion"));
        Integer page = positive(anchor.path("pageOrSlide"));
        var paragraphNode = anchor.path("paragraph");
        String paragraph = paragraphNode.isNull() ? null : requiredText(stringValue(paragraphNode), 160);
        Double x = coordinate(anchor.path("x"));
        Double y = coordinate(anchor.path("y"));
        boolean valid = switch (kind) {
            case MEETING -> ref == null && versionId == null && version == null && page == null && paragraph == null && x == null && y == null;
            case SLIDE -> ref != null && versionId == null && version != null && page != null && paragraph == null && x == null && y == null;
            case DOCUMENT -> ref != null && version != null && (page != null || paragraph != null) && x == null && y == null;
            case CAPTURE -> ref != null && versionId != null && version != null && page == null && paragraph == null && x != null && y != null;
        };
        if (!valid) throw new ApiFailure(VALIDATION_FAILED);
        return new MeetingConversation.Anchor(kind, ref, versionId, version, page, paragraph, x, y);
    }

    private static UUID id(JsonNode value) {
        return value.isNull() ? null : parseUuid(stringValue(value));
    }

    private static Integer positive(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 1) throw new ApiFailure(VALIDATION_FAILED);
        return value.asInt();
    }

    private static Double coordinate(JsonNode value) {
        if (value.isNull()) return null;
        if (!value.isNumber()) throw new ApiFailure(VALIDATION_FAILED);
        double fraction = value.asDouble();
        if (!Double.isFinite(fraction) || fraction < 0 || fraction > 1) throw new ApiFailure(VALIDATION_FAILED);
        return fraction;
    }
}
