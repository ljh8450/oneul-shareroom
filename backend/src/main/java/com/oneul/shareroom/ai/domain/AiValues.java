package com.oneul.shareroom.ai.domain;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

import com.oneul.shareroom.api.ApiFailure;

import tools.jackson.databind.JsonNode;

import java.util.*;

public final class AiValues {
    private AiValues() {}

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

    public static List<UUID> ids(JsonNode body, String key, int limit) {
        var list = body.path(key);
        if (list.isMissingNode()) return List.of();
        if (!list.isArray() || list.size() > limit) throw new ApiFailure(VALIDATION_FAILED);
        Set<UUID> selected = new LinkedHashSet<>();
        for (var item : list)
            if (!selected.add(parseUuid(stringValue(item))))
                throw new ApiFailure(VALIDATION_FAILED);
        return List.copyOf(selected);
    }

}
