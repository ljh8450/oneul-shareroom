package com.oneul.shareroom.push.application;

import java.util.UUID;

import com.oneul.shareroom.push.infrastructure.NoticePushJobs;
import com.oneul.shareroom.push.infrastructure.WebPushSender;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import static com.oneul.shareroom.push.infrastructure.NoticePushJobs.Status.*;

public class NoticePushWorker {
    private static final Logger LOG = LoggerFactory.getLogger(NoticePushWorker.class);
    private final NoticePushJobs jobs;
    private final WebPushSender sender;

    public NoticePushWorker(NoticePushJobs jobs, WebPushSender sender) {
        this.jobs = jobs;
        this.sender = sender;
    }

    @Scheduled(fixedDelay = 1_000)
    public void poll() {
        try {
            for (int count = 0; count < 12; count++) {
                var claim = jobs.claim();
                if (claim.isEmpty()) return;
                send(claim.get());
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException failure) {
            LOG.error("Notice Web Push poll failed ({})", failure.getClass().getSimpleName());
        }
    }

    private void send(UUID id) throws InterruptedException {
        var pending = jobs.device(id);
        if (pending.isEmpty()) {
            jobs.finish(id, CANCELED, "ACCESS_CHANGED");
            return;
        }
        var delivery = pending.get();
        var result = sender.sendNotice(delivery.subscription(), "notice-" + delivery.recipientId(), delivery.expiresAt(), delivery.role(),
                () -> jobs.authorized(id, delivery.role()));
        if (result.outcome() == WebPushSender.Outcome.CLAIM_LOST && delivery.role() != null && jobs.authorized(id)) {
            result = sender.sendNotice(delivery.subscription(), "notice-" + delivery.recipientId(), delivery.expiresAt(),
                    () -> jobs.authorized(id));
        }
        switch (result.outcome()) {
            case ACCEPTED -> jobs.finish(id, ACCEPTED, null);
            case CLAIM_LOST -> jobs.finish(id, CANCELED, "ACCESS_CHANGED");
            default -> jobs.finish(id, FAILED, result.error());
        }
    }
}
