package com.oneul.shareroom.today.web;

import java.util.Set;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.today.domain.PlannerChanges.TaskPatch;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;

final class PersonalTaskWrite {
    private PersonalTaskWrite() {}

    private static final Set<String> FIELDS = Set.of("expectedVersion", "isCompleted", "memo");

    static TaskPatch parse(JsonNode body) {
        if (body == null || !body.isObject() || !FIELDS.containsAll(body.propertyNames())) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        int version = ApiRequest.expectedVersion(body);
        JsonNode completed = body.get("isCompleted");
        JsonNode memo = body.get("memo");
        if ((completed == null && memo == null) || (completed != null && !completed.isBoolean())) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        String text = memo == null || memo.isNull() ? null : boundedText(stringValue(memo), 1000);
        return new TaskPatch(version, completed == null ? null : completed.asBoolean(), memo != null, text);
    }
}
