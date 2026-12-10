package com.oneul.shareroom.notice.web;

import java.util.List;
import java.util.TreeSet;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.notice.application.Notices.Audience;
import com.oneul.shareroom.notice.application.Notices.Compose;

import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;

final class NoticeInputs {
    private NoticeInputs() {}

    static Compose parseCompose(JsonNode body) {
        requireObjectSize(body, 6);
        var audience = enumValue(Audience.class, stringValue(body.path("audience")));
        var ids = body.path("membershipIds");
        if (!ids.isArray() || ids.size() > 100 || ids.isEmpty() != (audience == Audience.TEAM)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        var members = new TreeSet<UUID>();
        for (var value : ids) {
            if (!members.add(parseUuid(stringValue(value)))) throw new ApiFailure(VALIDATION_FAILED);
        }
        var source = body.path("sourceMessageId");
        return new Compose(requiredText(stringValue(body.path("title")), 120),
                requiredText(stringValue(body.path("body")), 2000), audience, List.copyOf(members),
                timestamp(body.path("deliverAt")), source.isNull() ? null : parseUuid(stringValue(source)));
    }
}
