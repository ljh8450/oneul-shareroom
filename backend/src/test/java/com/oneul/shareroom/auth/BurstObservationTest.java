package com.oneul.shareroom.auth;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BurstObservationTest {
    private static BurstObservation variant(String value) {
        return BurstObservation.from(Map.of(
                "SHAREROOM_RELIABILITY","burst", "SR_RATE","120", "SR_OBSERVATION",value));
    }

    @Test void legacyBurstKeepsBothStepsAndObservationRequiresTheExplicitBaseline() {
        var original = BurstObservation.from(Map.of());
        assertThat(original).isEqualTo(BurstObservation.NONE);
        assertThat(original.eventRate(30)).isEqualTo(120);
        assertThat(original.eventRate(120)).isEqualTo(300);
        assertThat(original.flankSeconds()).isEqualTo(300);
        assertThat(original.eventSeconds()).isEqualTo(60);
        for (var env : List.of(
                Map.of("SHAREROOM_RELIABILITY","steady","SR_RATE","120","SR_OBSERVATION","plain"),
                Map.of("SHAREROOM_RELIABILITY","small","SR_RATE","120","SR_OBSERVATION","delay"),
                Map.of("SHAREROOM_RELIABILITY","burst","SR_OBSERVATION","smoke"),
                Map.of("SHAREROOM_RELIABILITY","burst","SR_RATE","30","SR_OBSERVATION","probe"),
                Map.of("SHAREROOM_RELIABILITY","burst","SR_RATE","300","SR_OBSERVATION","surge")))
            assertThatIllegalArgumentException().isThrownBy(() -> BurstObservation.from(env));
        for (String value : List.of("", "none", "PROBE", "unexpected"))
            assertThatIllegalArgumentException().isThrownBy(() -> variant(value));
    }

    @Test void onlySurgeChangesTheRateAndOnlySmokeShortensTheThreeWindows() {
        for (String value : List.of("plain","surge","probe","delay","smoke")) {
            var profile = variant(value);
            boolean smoke = value.equals("smoke");
            assertThat(profile.flankSeconds()).isEqualTo(smoke ? 50 : 300);
            assertThat(profile.eventSeconds()).isEqualTo(smoke ? 50 : 60);
            assertThat(profile.eventRate(120)).isEqualTo(value.equals("surge") ? 300 : 120);
            assertThat(profile.watchesSave()).isEqualTo(List.of("probe","delay","smoke").contains(value));
        }
    }

    @Test void savePercentilesPoolOnlyRawSuccessfulApplicationWrites() {
        var stats = new ReliabilityLoad.Stats();
        for (int i=0;i<16;i++) stats.record("task.create",201,1_000_000,0);
        stats.record("task.edit",200,2_000_000,0);
        stats.record("prep.capture.hot",201,3_000_000,0);
        stats.record("prep.edit.other",200,4_000_000,0);
        stats.record("prep.leader.other",200,100_000_000,0);
        stats.record("task.edit",503,200_000_000,0);
        stats.record("task.read",200,200_000_000,0);
        stats.record("probe.during.edit",200,200_000_000,0);
        stats.record("probe.after.edit",200,200_000_000,0);
        var plain = (Map<?,?>) stats.report(false).get("milliseconds");
        assertThat(plain.containsKey("save")).isFalse();
        var observed = (Map<?,?>) stats.report(true).get("milliseconds");
        assertThat(observed.get("save")).isEqualTo(Map.of("n",20,"p50",1.0,"p95",4.0,"p99",100.0));
    }
}
