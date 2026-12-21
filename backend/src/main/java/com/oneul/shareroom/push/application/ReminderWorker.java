package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.ReminderJobs;
import com.oneul.shareroom.push.infrastructure.ReminderJobs.Claim;
import com.oneul.shareroom.push.infrastructure.ReminderJobs.Delivery;
import com.oneul.shareroom.push.infrastructure.ReminderJobs.Status;
import com.oneul.shareroom.push.infrastructure.WebPushSender;

public class ReminderWorker implements PushBatch {
    private static final int POLL_LIMIT = 12;
    private final ReminderJobs jobs;
    private final WebPushSender sender;
    private final Clock clock;

    public ReminderWorker(ReminderJobs jobs, WebPushSender sender, Clock clock) {
        this.jobs = jobs;
        this.sender = sender;
        this.clock = clock;
    }

    @Override
    public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        for (int count = 0; count < POLL_LIMIT && running.getAsBoolean(); count++) {
            var claim = jobs.claimNext();
            if (claim.isEmpty()) return;
            process(claim.get(), observe);
        }
    }

    public void process(Claim claim) throws InterruptedException {
        process(claim, ignored -> {});
    }

    private void process(Claim claim, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        var pending = jobs.beginAttempt(claim);
        if (pending.isEmpty()) {
            return;
        }
        var delivery = pending.get();
        String role = jobs.preparationRole(delivery);
        var result = sender.send(delivery, role, () -> jobs.holdsLease(claim)
                && (role == null || role.equals(jobs.preparationRole(delivery))));
        if (result.outcome() == WebPushSender.Outcome.CLAIM_LOST && role != null && jobs.holdsLease(claim)) {
            // A last-moment change to optional consent must not consume the basic reminder.
            result = sender.send(delivery, () -> jobs.holdsLease(claim));
        }
        observe.accept(result);
        Instant now = clock.instant();
        switch (result.outcome()) {
            case ACCEPTED -> jobs.finish(claim, Status.ACCEPTED, null, null, now);
            case REJECTED -> jobs.finish(claim, Status.FAILED, result.error(), null, now);
            case EXPIRED -> jobs.finish(claim, Status.EXPIRED, result.error(), null, now);
            case GONE -> jobs.expireSubscription(claim, delivery, result.error());
            case RETRY -> retry(claim, delivery, result, now);
            case CLAIM_LOST -> { /* The next holder or cancellation owns the row. */ }
        }
    }

    private void retry(Claim claim, Delivery delivery, WebPushSender.Result result, Instant now) {
        long delay = Math.min(60, 5L << Math.min(4, delivery.attemptCount() - 1));
        Instant retryAt = now.plusSeconds(delay);
        Instant requestedByProvider = retryAfter(result.retryAfter(), now);
        if (requestedByProvider.isAfter(retryAt)) {
            retryAt = requestedByProvider;
        }
        if (retryAt.isBefore(delivery.startsAt())) {
            jobs.finish(claim, Status.PENDING, result.error(), retryAt, now);
        } else {
            jobs.finish(claim, Status.EXPIRED, result.error(), null, now);
        }
    }

    static Instant retryAfter(String header, Instant now) {
        if (header == null) {
            return now;
        }
        String value = header.strip();
        if (value.matches("[0-9]+")) {
            try {
                return now.plusSeconds(Math.min(86_400, Long.parseLong(value)));
            } catch (NumberFormatException tooLong) {
                return now.plusSeconds(86_400);
            }
        }
        try {
            return ZonedDateTime.parse(value, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant();
        } catch (DateTimeParseException invalid) {
            return now;
        }
    }
}
