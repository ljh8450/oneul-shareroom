package com.oneul.shareroom.meeting;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;

final class MeetingDraftWrite {
    private static final Set<String> CREATE_FIELDS =
            Set.of("kind", "title", "meetingPurpose", "templateVersionId", "sourceMaterialIds", "sourceFileIds", "interview");
    private static final Set<String> UPDATE_FIELDS =
            Set.of("title", "blocks", "interview", "expectedVersion", "templateVersionId", "sourceMaterialIds", "sourceFileIds");

    private MeetingDraftWrite() {}

    static Create parseCreate(JsonNode body) {
        requireFields(body, CREATE_FIELDS);
        Kind kind = enumValue(Kind.class, stringValue(body.path("kind")));
        Interview interview = parseInterview(body.path("interview"));
        validateInterview(kind, interview);
        return new Create(kind, enumValue(Purpose.class, stringValue(body.path("meetingPurpose"))),
                requiredText(stringValue(body.path("title")), 120), sources(body, true), interview);
    }

    static Update parseUpdate(JsonNode body) {
        requireFields(body, UPDATE_FIELDS);
        var items = body.path("blocks");
        if (!items.isArray() || items.isEmpty() || items.size() > 40) throw new ApiFailure(VALIDATION_FAILED);
        var blocks = new ArrayList<Block>(items.size());
        for (JsonNode item : items) {
            requireObjectSize(item, 3);
            var notes = item.path("speakerNotes");
            blocks.add(new Block(requiredText(stringValue(item.path("title")), 120),
                    requiredText(stringValue(item.path("body")), 4000),
                    notes.isNull() ? null : boundedText(stringValue(notes), 2000)));
        }
        return new Update(requiredText(stringValue(body.path("title")), 120),
                new Content(List.copyOf(blocks), parseInterview(body.path("interview"))),
                sources(body, false), expectedVersion(body));
    }

    static void validateInterview(Kind kind, Interview interview) {
        if ((kind == Kind.PRESENTATION) != (interview != null)) throw new ApiFailure(VALIDATION_FAILED);
    }

    private static Interview parseInterview(JsonNode node) {
        if (node.isNull()) return null;
        requireObjectSize(node, 4);
        return new Interview(enumValue(Role.class, stringValue(node.path("role"))),
                requiredText(stringValue(node.path("topic")), 120),
                requiredText(stringValue(node.path("message")), 1200),
                requiredText(stringValue(node.path("evidence")), 2000));
    }

    private static SourceSelection sources(JsonNode body, boolean create) {
        if (!create && !body.has("templateVersionId") && !body.has("sourceMaterialIds") && !body.has("sourceFileIds")) {
            return null;
        }
        var template = body.path("templateVersionId");
        UUID templateId = template.isNull() ? null : parseUuid(stringValue(template));
        var materials = ids(body.path("sourceMaterialIds"));
        var files = create && !body.has("sourceFileIds") ? List.<UUID>of() : ids(body.path("sourceFileIds"));
        if (materials.size() + files.size() > 30) throw new ApiFailure(VALIDATION_FAILED);
        return new SourceSelection(templateId, materials, files);
    }

    private static List<UUID> ids(JsonNode values) {
        if (!values.isArray() || values.size() > 30) throw new ApiFailure(VALIDATION_FAILED);
        var result = new ArrayList<UUID>(values.size());
        for (JsonNode value : values) result.add(parseUuid(stringValue(value)));
        if (new HashSet<>(result).size() != result.size()) throw new ApiFailure(VALIDATION_FAILED);
        return List.copyOf(result);
    }

    private static void requireFields(JsonNode body, Set<String> allowed) {
        if (body == null || !body.isObject() || !allowed.containsAll(body.propertyNames())) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    enum Kind { AGENDA, PRESENTATION }
    enum Purpose { STUDY, PROJECT }
    enum Role { FACILITATOR, PRESENTER }
    record Interview(Role role, String topic, String message, String evidence) {}
    record SourceSelection(UUID templateVersionId, List<UUID> materialIds, List<UUID> fileIds) {}
    record Block(String title, String body, String speakerNotes) {}
    record Content(List<Block> blocks, Interview interview) {}
    record Create(Kind kind, Purpose purpose, String title, SourceSelection sources, Interview interview) {}
    record Update(String title, Content content, SourceSelection sources, int expectedVersion) {}
}
