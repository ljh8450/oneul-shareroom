package com.oneul.shareroom.push.web;

import java.net.URI;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.domain.PushKeys;
import com.oneul.shareroom.push.domain.SubscriptionInput;

import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

final class PushWrite {
    private PushWrite() {}

    static SubscriptionInput parse(JsonNode body) {
        ApiRequest.requireObjectSize(body, 2);
        String endpoint = ApiRequest.httpsUrl(ApiRequest.stringValue(body.path("endpoint")));
        if (URI.create(endpoint).getRawFragment() != null) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        JsonNode keys = body.path("keys");
        ApiRequest.requireObjectSize(keys, 2);
        String p256dh = ApiRequest.stringValue(keys.path("p256dh"));
        String auth = ApiRequest.stringValue(keys.path("auth"));
        if (!PushKeys.validPublicKey(p256dh) || PushKeys.decode(auth).length != 16) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return new SubscriptionInput(endpoint, p256dh, auth);
    }
}
