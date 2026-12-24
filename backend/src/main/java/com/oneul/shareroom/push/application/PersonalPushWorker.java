package com.oneul.shareroom.push.application;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.PersonalPushJobs;
import com.oneul.shareroom.push.infrastructure.WebPushSender;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
public class PersonalPushWorker implements PushBatch {
    private final PersonalPushJobs jobs;
    private final WebPushSender sender;

    public PersonalPushWorker(PersonalPushJobs jobs, WebPushSender sender) {
        this.jobs = jobs;
        this.sender = sender;
    }

    @Override
    public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        for (var job : jobs.due()) {
            if (!running.getAsBoolean()) return;
            var claim = jobs.claim(job);
            if (claim == null) continue;
            var result = sender.sendPersonal(claim.device(), job.reminder(), job.due().toInstant().plusSeconds(3600),
                    claim.message(), () -> jobs.authorize(job, claim));
            observe.accept(result);
            if (result.outcome() != WebPushSender.Outcome.CLAIM_LOST) {
                jobs.finish(job, claim, result);
            }
        }
    }
}
