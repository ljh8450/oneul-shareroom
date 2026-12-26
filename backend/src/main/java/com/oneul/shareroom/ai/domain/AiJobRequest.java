package com.oneul.shareroom.ai.domain;

import java.util.Base64;
import java.util.List;
import java.util.UUID;
import com.oneul.shareroom.api.ApiFailure;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.ai.domain.AiValues.*;
import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;

public record AiJobRequest(Kind kind, UUID teamId, UUID meetingId, JsonNode body) {
    @Override
    public String toString() {
        return "AiJobRequest[kind=" + kind + "]";
    }

    public enum Kind {
        TEAM_AGENDA,
        TEAM_MINUTES,
        TEAM_SLIDES,
        SEMANTIC_FEEDBACK,
        PERSONAL_PLAN,
        PERSONAL_AUDIO,
        INK_OR_SKETCH,
        MEETING_TRANSCRIPT
    }

    public void validate() {
        JsonNode input = body;
        boolean team = teamId != null;
        if (!input.path("externalConsent").isBoolean()
                || !input.path("externalConsent").asBoolean()) throw new ApiFailure(FORBIDDEN);
        if ("document".equals(input.path("fieldAssist").asString("").strip())) {
            // Only the selected excerpt may leave the browser. No attached files,
            // reference IDs, team context, planner targets or other metadata.
            requireObjectSize(input, 6);
            if (kind != Kind.PERSONAL_PLAN || team || meetingId != null
                    || !kind.name().equals(input.path("kind").asString(""))
                    || !"document".equals(input.path("fieldAssist").asString(""))
                    || !List.of("text", "number").contains(input.path("editKind").asString("")))
                throw new ApiFailure(VALIDATION_FAILED);
            required(input, "text", 1500);
            required(input, "editInstruction", 300);
            return;
        }
        if (input.has("editKind") || input.has("editInstruction")) throw new ApiFailure(VALIDATION_FAILED);
        if (kind != Kind.INK_OR_SKETCH
                && team
                        != (kind.name().startsWith("TEAM_")
                                || kind == Kind.SEMANTIC_FEEDBACK
                                || kind == Kind.MEETING_TRANSCRIPT))
            throw new ApiFailure(VALIDATION_FAILED);
        String text = field(input, "text", 12000);
        var audio = field(input, "audio", 8000000);
        var image = field(input, "image", 6000000);
        if (audio != null
                && (!(kind == Kind.PERSONAL_AUDIO || kind == Kind.MEETING_TRANSCRIPT)
                        || !validData(audio, "audio/(webm|mp4|wav|mpeg)")))
            throw new ApiFailure(VALIDATION_FAILED);
        if (image != null && (kind != Kind.INK_OR_SKETCH || !validData(image, "image/(png|jpeg)")))
            throw new ApiFailure(VALIDATION_FAILED);
        String photo = field(input, "photo", 4000000);
        if (photo != null && (kind != Kind.INK_OR_SKETCH || !validData(photo, "image/(png|jpeg)")))
            throw new ApiFailure(VALIDATION_FAILED);
        String ink = field(input, "ink", 400000);
        if (ink != null && kind != Kind.INK_OR_SKETCH) throw new ApiFailure(VALIDATION_FAILED);
        var area = input.path("area");
        if (area.isObject()) {
            for (String key : List.of("x", "y", "width", "height"))
                if (!area.path(key).isNumber()
                        || area.path(key).asDouble() < 0
                        || area.path(key).asDouble() > 1) throw new ApiFailure(VALIDATION_FAILED);
            if (area.path("width").asDouble() == 0
                    || area.path("height").asDouble() == 0
                    || area.path("width").asDouble() + area.path("x").asDouble() > 1.000001
                    || area.path("height").asDouble() + area.path("y").asDouble() > 1.000001)
                throw new ApiFailure(VALIDATION_FAILED);
        } else if (!area.isNull() && !area.isMissingNode()) throw new ApiFailure(VALIDATION_FAILED);
        if ((text == null || text.isBlank())
                && audio == null
                && image == null
                && ids(input, "sourceMaterialIds", 30).isEmpty()
                && ids(input, "assetIds", 12).isEmpty()
                && ids(input, "feedbackIds", 100).isEmpty()
                && id(input, "previousDecisionId") == null) throw new ApiFailure(VALIDATION_FAILED);
    }

    private static boolean validData(String url, String types) {
        int comma = url.indexOf(',');
        if (comma < 0
                || comma > 60
                || !url.substring(0, comma).matches("data:" + types + ";base64")) return false;
        try {
            return Base64.getDecoder().decode(url.substring(comma + 1)).length > 0;
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }
}
