package com.oneul.shareroom.auth;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** UTC enables correlation. Only elapsed times from this one process measure intervals. */
final class RecoveryTimeline {
    private static final List<String> STEPS = List.of(
            "keptStart", "keptAck", "dumpStart", "dumpReady", "lostStart", "lostAck",
            "outage", "detected", "dbReady", "ledgerReady", "authenticated", "newAck", "readBack");
    private static final Map<String,Integer> EXPECTED = Map.ofEntries(
            Map.entry("confirmed",2), Map.entry("retained",1), Map.entry("missing",1),
            Map.entry("freshRows",1), Map.entry("acceptedStillPending",0),
            Map.entry("session",401), Map.entry("revoked",404), Map.entry("authenticated",200),
            Map.entry("retainedRead",200), Map.entry("replay",200),
            Map.entry("newWrite",201), Map.entry("readBack",200));
    private final Clock clock;
    private final LongSupplier nanoTime;
    private final Map<String,String> utc = new LinkedHashMap<>();
    private final Map<String,Long> elapsedUs = new LinkedHashMap<>();
    private final Map<String,Integer> observed = new LinkedHashMap<>();
    private long origin;

    RecoveryTimeline() {
        this(Clock.systemUTC(), System::nanoTime);
    }

    RecoveryTimeline(Clock clock, LongSupplier nanoTime) {
        this.clock = clock;
        this.nanoTime = nanoTime;
    }

    void mark(String step) {
        int next = elapsedUs.size();
        if (next == STEPS.size() || !STEPS.get(next).equals(step))
            throw new IllegalStateException("Unexpected recovery event");
        long tick = nanoTime.getAsLong();
        if (next == 0) origin = tick;
        long elapsed = (tick - origin) / 1_000;
        if (next > 0 && elapsed < elapsedUs.get(STEPS.get(next-1)))
            throw new IllegalStateException("Monotonic time regressed");
        elapsedUs.put(step, elapsed);
        utc.put(step, clock.instant().toString());
    }

    long milliseconds(String start, String end) {
        return (elapsedUs.get(end) - elapsedUs.get(start)) / 1_000;
    }

    void check(String key, int value) {
        if (!EXPECTED.containsKey(key) || observed.containsKey(key))
            throw new IllegalStateException("Unexpected recovery check");
        if (EXPECTED.get(key) != value) throw new AssertionError("Unexpected recovery outcome for " + key);
        observed.put(key, value);
    }

    // Called only after the HTTP and database assertions, including the original-source cleanup.
    Map<String,Object> evidence(int blocks) {
        if (elapsedUs.size() != STEPS.size() || !observed.equals(EXPECTED))
            throw new IllegalStateException("Incomplete recovery");
        var fields = new LinkedHashMap<String,Object>();
        fields.put("schema", 1);
        fields.put("blocks", blocks);
        fields.put("days", blocks == 1 ? 90 : 365);
        fields.put("storage", "separate-container");
        fields.put("detector", "jdbc-55000");
        fields.put("targets", "unassessed");
        fields.putAll(observed);
        fields.put("utc", utc);
        fields.put("elapsedUs", elapsedUs);
        return fields;
    }
}
