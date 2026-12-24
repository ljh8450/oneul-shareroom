package com.oneul.shareroom.push.application;

import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.NoticePushJobs;
import com.oneul.shareroom.push.infrastructure.PushMessage;
import com.oneul.shareroom.push.infrastructure.WebPushSender;

import static com.oneul.shareroom.push.infrastructure.NoticePushJobs.Status.*;

public class NoticePushWorker implements PushBatch {
    private final NoticePushJobs jobs;
    private final WebPushSender sender;

    public NoticePushWorker(NoticePushJobs jobs, WebPushSender sender) {
        this.jobs = jobs;
        this.sender = sender;
    }

    @Override
    public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        for (int count = 0; count < 12 && running.getAsBoolean(); count++) {
            var claim = jobs.claim();
            if (claim.isEmpty()) return;
            send(claim.get(), observe);
        }
    }

    private void send(UUID id, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        var pending = jobs.device(id);
        if (pending.isEmpty()) {
            jobs.finish(id, CANCELED, "ACCESS_CHANGED");
            return;
        }
        var delivery = pending.get();
        String tag = "notice-" + delivery.recipientId();
        var result = sender.sendNotice(delivery.subscription(), tag, delivery.expiresAt(),
                delivery.message(), () -> jobs.authorized(id, delivery.role()));
        if (result.outcome() == WebPushSender.Outcome.CLAIM_LOST && delivery.role() != null && jobs.authorized(id)) {
            result = sender.sendNotice(delivery.subscription(), tag, delivery.expiresAt(),
                    PushMessage.MEETING_PREPARATION, () -> jobs.authorized(id));
        }
        observe.accept(result);
        switch (result.outcome()) {
            case ACCEPTED -> jobs.finish(id, ACCEPTED, null);
            case CLAIM_LOST -> jobs.finish(id, CANCELED, "ACCESS_CHANGED");
            default -> jobs.finish(id, "NETWORK_ERROR".equals(result.error()) ? UNKNOWN : FAILED, result.error());
        }
    }
}
