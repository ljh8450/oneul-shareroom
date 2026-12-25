package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.oneul.shareroom.push.infrastructure.WebPushSender.Result;
import com.oneul.shareroom.support.IdlePoll;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
class PushDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(PushDispatcher.class);
    private final ExecutorService executor = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("push-dispatch-", 0).factory());
    private final Clock clock;
    private final MeterRegistry registry;
    private final Lane meeting;
    private final Lane personal;
    private final Lane notice;
    private final Lane interaction;
    private final IdlePoll personalPoll = new IdlePoll();
    private final IdlePoll interactionPoll = new IdlePoll();

    PushDispatcher(ReminderWorker meeting, PersonalPushWorker personal, NoticePushWorker notice,
            InteractionPushWorker interaction, Clock clock, MeterRegistry registry) {
        this.clock = clock;
        this.registry = registry;
        this.meeting = new Lane("meeting", meeting);
        this.personal = new Lane("personal", personal);
        this.notice = new Lane("notice_delivery", notice);
        this.interaction = new Lane("interaction", interaction);
    }

    void dispatch(boolean meetingsDue, boolean noticesDue) {
        meeting.tick(meetingsDue);
        notice.tick(noticesDue);
    }

    void publicationsReady() {
        notice.tick(true);
    }

    void observeQueues(boolean personalReady, boolean interactionReady, long startedAt) {
        if (personalPoll.observe(personalReady, startedAt)) personal.tick(true);
        if (interactionPoll.observe(interactionReady, startedAt)) interaction.tick(true);
    }

    @Scheduled(fixedDelay = 5000)
    void personal() { personal.tick(!personalPoll.covered(System.nanoTime())); }

    @Scheduled(fixedDelay = 2000)
    void interactions() { interaction.tick(!interactionPoll.covered(System.nanoTime())); }

    private boolean running() {
        return !executor.isShutdown() && !Thread.currentThread().isInterrupted();
    }

    @PreDestroy
    void stop() {
        // Stop taking work first. Give one in-flight provider timeout (5 s) plus DB finalization.
        executor.shutdown();
        try {
            if (!executor.awaitTermination(8, TimeUnit.SECONDS)) executor.shutdownNow();
        } catch (InterruptedException stopped) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private final class Lane {
        private final String queue;
        private final PushBatch batch;
        private final AtomicBoolean busy = new AtomicBoolean();
        private volatile double lastSuccess = Double.NaN;

        Lane(String queue, PushBatch batch) {
            this.queue = queue;
            this.batch = batch;
            Gauge.builder("shareroom.push.worker.last.success", this, lane -> lane.lastSuccess)
                    .tag("queue", queue).baseUnit("seconds").description("Unix time of last completed poll")
                    .register(registry);
        }

        void tick(boolean hasWork) {
            if (!running()) return;
            // At most one task per queue, four total. Coalesce ticks instead of accumulating work.
            if (!busy.compareAndSet(false, true)) {
                registry.counter("shareroom.push.worker.skips", "queue", queue).increment();
                return;
            }
            // An empty database poll is a heartbeat unless a provider is still in flight.
            if (!hasWork) {
                try {
                    lastSuccess = clock.instant().getEpochSecond();
                } finally {
                    busy.set(false);
                }
                return;
            }
            try {
                executor.execute(this::poll);
            } catch (RejectedExecutionException shutdown) {
                busy.set(false);
                if (!executor.isShutdown()) throw shutdown;
            }
        }

        private void poll() {
            try {
                if (!running()) return;
                batch.runBatch(PushDispatcher.this::running, this::observe);
                if (running()) lastSuccess = clock.instant().getEpochSecond();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException failure) {
                // Provider messages can contain credentials or subscription endpoints.
                registry.counter("shareroom.push.worker.failures", "queue", queue).increment();
                LOG.warn("Push poll failed queue={} ({})", queue, failure.getClass().getSimpleName());
            } finally {
                busy.set(false);
            }
        }

        private void observe(Result result) {
            String outcome = "NETWORK_ERROR".equals(result.error()) ? "unknown"
                    : result.outcome().name().toLowerCase(Locale.ROOT);
            registry.counter("shareroom.push.results", "queue", queue, "outcome", outcome).increment();
        }
    }
}
