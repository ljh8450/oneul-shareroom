package com.oneul.shareroom.push.domain;

public record SubscriptionInput(String endpoint, String p256dh, String auth) {
    @Override
    public String toString() {
        return "SubscriptionInput[redacted]";
    }
}
