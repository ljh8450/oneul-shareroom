package com.oneul.shareroom.meeting.infrastructure;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.files.cleanup.enabled", matchIfMissing = true)
class RevokedFileCleanupWorker {
    private static final Logger log = LoggerFactory.getLogger(RevokedFileCleanupWorker.class);
    private final RevokedFileCleanup cleanup;

    RevokedFileCleanupWorker(RevokedFileCleanup cleanup) {
        this.cleanup = cleanup;
    }

    @Scheduled(initialDelayString = "${shareroom.files.cleanup.initial-delay:PT1M}", fixedDelayString = "PT1H")
    void run() {
        try {
            int versions = cleanup.purgeExpired();
            log.info("Revoked file cleanup completed: {} versions deleted", versions);
        } catch (RuntimeException failure) {
            // The transaction has rolled back. Database error details can include file identifiers.
            log.warn("Revoked file cleanup failed, will retry next run: {}", failure.getClass().getSimpleName());
        }
    }
}
