package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.ai.infrastructure.AiProvider;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "shareroom.ai.worker.enabled", matchIfMissing = true)
class AiWorker {
    private final AiJobs jobs;
    private final AiProvider provider;
    private final JdbcTemplate db;

    private final AiCallUsage usage;
    private final Map<AiJobs.Completion, Counter> completed = new EnumMap<>(AiJobs.Completion.class);

    AiWorker(AiJobs jobs, AiProvider provider, JdbcTemplate db, AiCallUsage usage, MeterRegistry registry) {
        this.usage = usage;
        this.jobs = jobs;
        this.provider = provider;
        this.db = db;
        for (var outcome : AiJobs.Completion.values()) {
            completed.put(outcome, registry.counter("shareroom.ai.jobs.completed",
                    "outcome", outcome.name().toLowerCase(Locale.ROOT)));
        }
    }

    private final java.util.concurrent.atomic.AtomicBoolean busy =
            new java.util.concurrent.atomic.AtomicBoolean();

    @Scheduled(fixedDelay = 1500)
    void poll() {
        if (busy.compareAndSet(false, true))
            Thread.startVirtualThread(
                    () -> {
                        try {
                            process();
                        } catch (RuntimeException failure) {
                            org.slf4j.LoggerFactory.getLogger(AiWorker.class)
                                    .warn(
                                            "AI job unavailable ({})",
                                            failure.getClass().getSimpleName());
                        } finally {
                            busy.set(false);
                        }
                    });
    }

    void process() {
        var work = jobs.claim();
        if (work == null) return;
        tools.jackson.databind.JsonNode result;
        try {
            result = provider.generate(work.job().kind(), work.job().input(), work.sources(), operation -> {
                jobs.checkBeforeTransfer(work);
                usage.reserve(work.job().kind(), operation);
            });
        } catch (AiCallUsage.LimitReached limit) {
            observe(jobs.finish(work, null, "DAILY_API_LIMIT"));
            return;
        } catch (RuntimeException failed) {
            observe(jobs.finish(
                    work,
                    null,
                    "PROVIDER_UNCONFIGURED".equals(failed.getMessage())
                            ? "PROVIDER_UNCONFIGURED"
                            : "PROVIDER_FAILED"));
            return;
        }
        observe(jobs.finish(work, result, null));
    }

    private void observe(AiJobs.Completion outcome) {
        if (outcome != null) completed.get(outcome).increment();
    }

    @Scheduled(fixedDelay = 3600000)
    void purge() {
        db.update("DELETE FROM ai_jobs WHERE created_at<=now()-interval '30 days'");
    }
}
