package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.support.IdlePoll;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "shareroom.ai.worker.enabled", matchIfMissing = true)
public class AiWorker {
    private final AiJobs jobs;
    private final AiPipeline provider;
    private final JdbcTemplate db;

    private final AiCallUsage usage;

    AiWorker(AiJobs jobs, AiPipeline provider, JdbcTemplate db, AiCallUsage usage) {
        this.usage = usage;
        this.jobs = jobs;
        this.provider = provider;
        this.db = db;
    }

    private final java.util.concurrent.atomic.AtomicBoolean busy =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final IdlePoll idlePoll = new IdlePoll();

    public boolean pollingEnabled() { return !jobs.paused(); }

    public void observeQueue(boolean candidate, long startedAt) {
        if (idlePoll.observe(candidate, startedAt)) poll();
    }

    @Scheduled(fixedDelay = 1500)
    void poll() {
        if (!jobs.paused() && !idlePoll.covered(System.nanoTime()) && busy.compareAndSet(false, true))
            Thread.startVirtualThread(
                    () -> {
                        try {
                            if (jobs.hasClaimable()) process();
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
            result = provider.generateTracked(work.job().kind(), work.job().input(), work.sources(), (operation, model) -> {
                var attempt = jobs.beginTransfer(work, operation, model);
                return (success, metrics) -> usage.finish(attempt, success,
                        new AiCallUsage.Usage(metrics.inputTokens(), metrics.outputTokens(), metrics.audioSeconds()));
            }, work.job().result().path("speech"), speech -> jobs.checkpoint(work, speech));
        } catch (AiCallUsage.LimitReached limit) {
            jobs.finish(work, null, "DAILY_API_LIMIT");
            return;
        } catch (AiMeter.UnknownTransfer unknown) {
            jobs.finish(work, null, "PROVIDER_UNKNOWN");
            return;
        } catch (RuntimeException failed) {
            jobs.finish(
                    work,
                    null,
                    switch (String.valueOf(failed.getMessage())) {
                        case "PROVIDER_UNCONFIGURED", "EMPTY_TRANSCRIPT", "TRANSCRIPT_TOO_LONG" -> failed.getMessage();
                        default -> "PROVIDER_FAILED";
                    });
            return;
        }
        jobs.finish(work, result, null);
    }

    @Scheduled(fixedDelay = 3600000)
    void purge() {
        db.update("DELETE FROM ai_jobs WHERE created_at<=now()-interval '30 days'");
    }
}
