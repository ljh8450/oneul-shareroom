package com.oneul.shareroom.ai;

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

    AiWorker(AiJobs jobs, AiProvider provider, JdbcTemplate db) {
        this.jobs = jobs;
        this.provider = provider;
        this.db = db;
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
            result = provider.generate(work.job().kind(), work.job().input(), work.sources(), () -> jobs.checkBeforeTransfer(work));
        } catch (RuntimeException failed) {
            jobs.finish(
                    work,
                    null,
                    "PROVIDER_UNCONFIGURED".equals(failed.getMessage())
                            ? "PROVIDER_UNCONFIGURED"
                            : "PROVIDER_FAILED");
            return;
        }
        jobs.finish(work, result, null);
    }

    @Scheduled(fixedDelay = 3600000)
    void purge() {
        db.update("DELETE FROM ai_jobs WHERE created_at<=now()-interval '30 days'");
    }
}
