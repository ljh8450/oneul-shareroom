package com.oneul.shareroom.push.application;

import com.oneul.shareroom.push.infrastructure.PersonalPushJobs;
import com.oneul.shareroom.push.infrastructure.WebPushSender;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
public class PersonalPushWorker {
    private final PersonalPushJobs jobs;
    private final WebPushSender sender;

    public PersonalPushWorker(PersonalPushJobs jobs, WebPushSender sender) {
        this.jobs = jobs;
        this.sender = sender;
    }

    @Scheduled(fixedDelay = 5000)
    public void poll() {
        for (var job : jobs.due()) {
            if (Thread.currentThread().isInterrupted()) return;
            var claim = jobs.claim(job);
            if (claim == null) continue;
            try {
                var result = sender.sendPersonal(claim.device(), job.reminder(), job.due().toInstant().plusSeconds(3600),
                        () -> jobs.authorize(job, claim));
                if (result.outcome() != WebPushSender.Outcome.CLAIM_LOST) {
                    jobs.finish(job, claim, result);
                }
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
