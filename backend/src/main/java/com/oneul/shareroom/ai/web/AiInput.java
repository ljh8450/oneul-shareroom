package com.oneul.shareroom.ai.web;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.domain.AiValues;

import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.enumValue;

final class AiInput {
    private AiInput() {}

    static AiJobRequest parse(JsonNode body) {
        var kind = enumValue(AiJobRequest.Kind.class, body.path("kind").asString(""));
        var team = AiValues.id(body, "teamId");
        var meeting = AiValues.id(body, "meetingId");
        if ((team == null) != (meeting == null)) throw new ApiFailure(VALIDATION_FAILED);
        return new AiJobRequest(kind, team, meeting, body);
    }
}
