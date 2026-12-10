package com.oneul.shareroom.meeting.web;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.application.MeetingCoordination.AttendanceEntry;
import com.oneul.shareroom.meeting.application.MeetingCoordination.AttendanceStatus;
import com.oneul.shareroom.meeting.application.MeetingCoordination.AttendanceWrite;
import com.oneul.shareroom.meeting.application.MeetingMinutes.DraftFields;
import com.oneul.shareroom.meeting.application.MeetingMinutes.DraftWrite;
import com.oneul.shareroom.meeting.application.MeetingMinutes.PublishWrite;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.api.ApiRequest.timestamp;

final class CoordinationInputs {
    private CoordinationInputs() {}

    static DraftWrite parseDraft(JsonNode body) {
        requireObjectSize(body, 8);
        return new DraftWrite(expectedVersion(body), new DraftFields(
                requiredText(stringValue(body.path("title")), 120), nullableId(body.path("templateMaterialId")),
                boundedText(stringValue(body.path("notes")), 4000), boundedText(stringValue(body.path("decision")), 4000),
                nullableId(body.path("assigneeMembershipId")), timestamp(body.path("dueAt")),
                timestamp(body.path("nextStartsAt"))));
    }

    static PublishWrite parsePublish(JsonNode body) {
        requireObjectSize(body, 3);
        var version = body.path("expectedDraftVersion");
        var notify = body.path("notifyAbsent");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 1
                || !notify.isBoolean()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new PublishWrite(parseUuid(stringValue(body.path("draftId"))), version.asInt(), notify.asBoolean());
    }

    private static UUID nullableId(JsonNode value) {
        return value.isNull() ? null : parseUuid(stringValue(value));
    }

    static List<Instant> parseCandidates(JsonNode body) {
        requireObjectSize(body, 1);
        var items = body.path("candidateTimes");
        if (!items.isArray() || items.size() > 20) throw new ApiFailure(VALIDATION_FAILED);
        var candidates = new HashSet<Instant>();
        for (JsonNode item : items) {
            Instant startsAt = timestamp(item);
            if (startsAt == null || !candidates.add(startsAt)) throw new ApiFailure(VALIDATION_FAILED);
        }
        return candidates.stream().sorted().toList();
    }

    static AttendanceWrite parseAttendance(JsonNode body) {
        requireObjectSize(body, 3);
        var confirmed = body.path("confirmed");
        var items = body.path("entries");
        if (!confirmed.isBoolean() || !items.isArray()) throw new ApiFailure(VALIDATION_FAILED);
        var entries = new ArrayList<AttendanceEntry>(items.size());
        var members = new HashSet<UUID>();
        for (JsonNode item : items) {
            requireObjectSize(item, 2);
            UUID id = parseUuid(stringValue(item.path("membershipId")));
            if (!members.add(id)) throw new ApiFailure(VALIDATION_FAILED);
            AttendanceStatus status = switch (stringValue(item.path("status"))) {
                case "PRESENT" -> AttendanceStatus.PRESENT;
                case "ABSENT" -> AttendanceStatus.ABSENT;
                case "UNKNOWN" -> AttendanceStatus.UNKNOWN;
                default -> throw new ApiFailure(VALIDATION_FAILED);
            };
            entries.add(new AttendanceEntry(id, status));
        }
        return new AttendanceWrite(expectedVersion(body), entries, confirmed.asBoolean());
    }
}
