package com.oneul.shareroom.entitlement.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.entitlement.domain.TeamEntitlement.Plan;
import com.oneul.shareroom.entitlement.domain.TeamEntitlement.Settings;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

final class EntitlementInput {
    private EntitlementInput() {}

    static Settings parse(JsonNode body) {
        if (body == null || !body.isObject() || (body.size() != 6 && body.size() != 7)
                || (body.size() == 7 && !body.has("metricsEnabled"))) throw new ApiFailure(VALIDATION_FAILED);
        var depth = body.path("historyDepth");
        if (!depth.isNull() && (!depth.isIntegralNumber() || !depth.canConvertToInt() || depth.asInt() < 0)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new Settings(enumValue(Plan.class, stringValue(body.path("plan"))), timestamp(body.path("validUntil")),
                depth.isNull() ? null : depth.asInt(), flag(body, "searchEnabled"), flag(body, "versionHistoryEnabled"),
                flag(body, "auditHistoryEnabled"), body.has("metricsEnabled") ? flag(body, "metricsEnabled") : null);
    }

    private static boolean flag(JsonNode body, String key) {
        if (!body.path(key).isBoolean()) throw new ApiFailure(VALIDATION_FAILED);
        return body.path(key).asBoolean();
    }
}
