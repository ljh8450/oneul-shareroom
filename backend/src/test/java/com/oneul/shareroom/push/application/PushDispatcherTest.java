package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.WebPushSender;
import com.oneul.shareroom.support.IdlePoll;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class PushDispatcherTest {
    @Test
    void staleOrUnavailableProbeCannotCoverAnIndependentTimer() {
        var timer = new IdlePoll();
        assertThat(timer.covered(0)).isFalse();
        assertThat(timer.observe(false, 0)).isFalse();
        assertThat(timer.covered(1_249_999_999L)).isTrue();
        assertThat(timer.covered(1_250_000_000L)).isFalse();
        assertThat(timer.observe(true, 1_300_000_000L)).isTrue();
        assertThat(timer.covered(1_300_000_001L)).isFalse();
        assertThat(timer.observe(true, 1_300_000_002L)).isFalse();
    }

    @Test
    void emptyQueuesHandOffAndWakeOnTheNextPositiveProbe() throws Exception {
        var metrics = new SimpleMeterRegistry();
        var deliveries = new CountDownLatch(2);
        var personal = new PersonalPushWorker(null, null) {
            @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) {
                deliveries.countDown();
            }
        };
        var interaction = new InteractionPushWorker(null, null) {
            @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) {
                deliveries.countDown();
            }
        };
        var dispatcher = new PushDispatcher(null, personal, null, interaction, Clock.systemUTC(), metrics);
        try {
            dispatcher.observeQueues(false, false, System.nanoTime());
            dispatcher.personal();
            dispatcher.interactions();
            assertThat(deliveries.getCount()).isEqualTo(2);
            dispatcher.observeQueues(true, true, System.nanoTime());
            assertThat(deliveries.await(5,TimeUnit.SECONDS)).isTrue();
        } finally {
            dispatcher.stop();
            metrics.close();
        }
    }

    @Test
    void emptyPollAdvancesOnlyIdleLanes() throws Exception {
        var clock = Clock.fixed(Instant.parse("2028-02-29T00:00:00Z"), ZoneOffset.UTC);
        var metrics = new SimpleMeterRegistry();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var blocked = new ReminderWorker(null, null, clock) {
            @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe)
                    throws InterruptedException {
                started.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
        };
        var dispatcher = new PushDispatcher(blocked, null, null, null, clock, metrics);
        try {
            dispatcher.dispatch(true, false);
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            dispatcher.dispatch(false, false);
            assertThat(metrics.get("shareroom.push.worker.last.success").tag("queue", "meeting").gauge().value())
                    .isNaN();
            assertThat(metrics.get("shareroom.push.worker.last.success").tag("queue", "notice_delivery").gauge().value())
                    .isEqualTo(clock.instant().getEpochSecond());
        } finally {
            release.countDown();
            dispatcher.stop();
            metrics.close();
        }
    }

    @Test
    void slowProviderCoalescesTicksButOtherQueuesCanFinish() throws Exception {
        var clock = Clock.fixed(Instant.parse("2028-02-29T00:00:00Z"), ZoneOffset.UTC);
        var metrics = new SimpleMeterRegistry();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var concurrent = new AtomicInteger();
        var other = new CountDownLatch(1);
        var blocked = new PersonalPushWorker(null, null) {
            @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe)
                    throws InterruptedException {
                concurrent.incrementAndGet();
                started.countDown();
                release.await(10, TimeUnit.SECONDS);
                observe.accept(new WebPushSender.Result(WebPushSender.Outcome.RETRY, "NETWORK_ERROR", null));
            }
        };
        var fresh = new InteractionPushWorker(null, null) {
            @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) {
                observe.accept(new WebPushSender.Result(WebPushSender.Outcome.ACCEPTED, null, null));
                other.countDown();
            }
        };
        var dispatcher = new PushDispatcher(null, blocked, null, fresh, clock, metrics);
        try {
            dispatcher.personal();
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            for (int i = 0; i < 100; i++) dispatcher.personal();
            dispatcher.interactions();
            assertThat(other.await(5, TimeUnit.SECONDS)).isTrue();
            var completed = metrics.get("shareroom.push.worker.last.success").tag("queue","interaction").gauge();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (Double.isNaN(completed.value()) && System.nanoTime() < deadline) Thread.sleep(10);
            assertThat(completed.value()).isEqualTo(clock.instant().getEpochSecond());
            assertThat(metrics.get("shareroom.push.worker.skips").tag("queue","personal").counter().count()).isEqualTo(100);
            assertThat(metrics.get("shareroom.push.results").tag("queue","interaction")
                    .tag("outcome","accepted").counter().count()).isOne();
            assertThat(metrics.get("shareroom.push.worker.last.success").tag("queue","personal").gauge().value()).isNaN();
        } finally {
            release.countDown();
            dispatcher.stop();
        }
        dispatcher.personal();
        assertThat(concurrent.get()).isOne();
        assertThat(metrics.get("shareroom.push.results").tag("queue","personal")
                .tag("outcome","unknown").counter().count()).isOne();
        metrics.close();
    }
}
