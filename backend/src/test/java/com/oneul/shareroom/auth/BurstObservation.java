package com.oneul.shareroom.auth;

import java.util.Map;

/** Optional paired measurements. The original burst profile remains available without this setting. */
enum BurstObservation {
    NONE, PLAIN, SURGE, PROBE, DELAY, SMOKE;

    static BurstObservation from(Map<String,String> env) {
        String value = env.get("SR_OBSERVATION");
        if (value == null) return NONE;
        if (!"burst".equals(env.get("SHAREROOM_RELIABILITY")) || !"120".equals(env.get("SR_RATE")))
            throw new IllegalArgumentException("SR_OBSERVATION requires SHAREROOM_RELIABILITY=burst and SR_RATE=120");
        return switch (value) {
            case "plain" -> PLAIN;
            case "surge" -> SURGE;
            case "probe" -> PROBE;
            case "delay" -> DELAY;
            case "smoke" -> SMOKE;
            default -> throw new IllegalArgumentException("Unknown SR_OBSERVATION");
        };
    }

    int flankSeconds() { return this == SMOKE ? 50 : 300; }
    int eventSeconds() { return this == SMOKE ? 50 : 60; }

    int eventRate(int baseline) {
        if (this == NONE) return baseline == 30 ? 120 : 300;
        return this == SURGE ? 300 : baseline;
    }

    boolean watchesSave() { return this == PROBE || this == DELAY || this == SMOKE; }
}
