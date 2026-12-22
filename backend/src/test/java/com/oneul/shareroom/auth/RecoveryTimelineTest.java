package com.oneul.shareroom.auth;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoveryTimelineTest {
    private static final Clock UTC = Clock.fixed(Instant.parse("2026-12-22T00:00:00Z"),ZoneOffset.UTC);

    @Test void fixedWallClockDoesNotFreezeElapsedTimesOrImplyAnAgreedObjective() {
        var ticks = new AtomicLong(9_000_000);
        var timeline = new RecoveryTimeline(UTC,() -> ticks.getAndAdd(1_250_000));
        for (String step : List.of("keptStart","keptAck","dumpStart","dumpReady","lostStart","lostAck",
                "outage","detected","dbReady","ledgerReady","authenticated","newAck","readBack"))
            timeline.mark(step);
        assertThatIllegalStateException().isThrownBy(() -> timeline.evidence(1));
        Map.ofEntries(Map.entry("confirmed",2),Map.entry("retained",1),Map.entry("missing",1),
                Map.entry("freshRows",1),Map.entry("acceptedStillPending",0),Map.entry("session",401),
                Map.entry("revoked",404),Map.entry("authenticated",200),Map.entry("retainedRead",200),
                Map.entry("replay",200),Map.entry("newWrite",201),Map.entry("readBack",200))
                .forEach(timeline::check);
        var fields = timeline.evidence(1);
        assertThat(fields).containsEntry("days",90).containsEntry("targets","unassessed");
        assertThat(timeline.evidence(10)).containsEntry("days",365);
        var times = (Map<?,?>) fields.get("elapsedUs");
        assertThat(times.get("keptStart")).isEqualTo(0L);
        assertThat(times.get("readBack")).isEqualTo(15_000L);
        assertThat(((Map<?,?>) fields.get("utc")).get("readBack")).isEqualTo(UTC.instant().toString());
        assertThat(timeline.milliseconds("detected","newAck")).isEqualTo(5);
    }

    @Test void missingRepeatedReorderedOrRegressingEventsCannotProduceSuccess() {
        var ticks = new AtomicLong();
        var timeline = new RecoveryTimeline(UTC,ticks::get);
        assertThatIllegalStateException().isThrownBy(() -> timeline.mark("keptAck"));
        timeline.mark("keptStart");
        assertThatIllegalStateException().isThrownBy(() -> timeline.mark("keptStart"));
        ticks.set(-2_000);
        assertThatIllegalStateException().isThrownBy(() -> timeline.mark("keptAck"));
        assertThatIllegalStateException().isThrownBy(() -> timeline.evidence(1));
    }

    @Test void failedOrUnknownOutcomesAndDuplicateChecksAreRejected() {
        var timeline = new RecoveryTimeline(UTC,System::nanoTime);
        assertThatThrownBy(() -> timeline.check("readBack",404)).isInstanceOf(AssertionError.class);
        assertThatThrownBy(() -> timeline.check("retained",2)).isInstanceOf(AssertionError.class);
        assertThatIllegalStateException().isThrownBy(() -> timeline.check("arbitrary",1));
        timeline.check("session",401);
        assertThatIllegalStateException().isThrownBy(() -> timeline.check("session",401));
    }
}
