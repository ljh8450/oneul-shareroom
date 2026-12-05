package com.oneul.shareroom.ai;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;

import com.oneul.shareroom.api.ApiFailure;

import tools.jackson.databind.JsonNode;

import java.util.*;

public final class AiInput {
    private AiInput() {}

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

    public static String field(JsonNode node, String key, int max) {
        var value = node.path(key);
        if (value.isMissingNode() || value.isNull()) return null;
        return boundedText(stringValue(value), max);
    }

    public static String required(JsonNode node, String key, int limit) {
        return requiredText(node.hasNonNull(key) ? field(node, key, limit) : "", limit);
    }

    public static UUID id(JsonNode node, String key) {
        String value = field(node, key, 36);
        return value == null ? null : parseUuid(value);
    }

    static List<UUID> ids(JsonNode body, String key, int limit) {
        var list = body.path(key);
        if (list.isMissingNode()) return List.of();
        if (!list.isArray() || list.size() > limit) throw new ApiFailure(VALIDATION_FAILED);
        Set<UUID> selected = new LinkedHashSet<>();
        for (var item : list)
            if (!selected.add(parseUuid(stringValue(item))))
                throw new ApiFailure(VALIDATION_FAILED);
        return List.copyOf(selected);
    }

    static void validate(JsonNode input, Kind kind, boolean team) {
        if (!input.path("externalConsent").isBoolean()
                || !input.path("externalConsent").asBoolean()) throw new ApiFailure(FORBIDDEN);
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
