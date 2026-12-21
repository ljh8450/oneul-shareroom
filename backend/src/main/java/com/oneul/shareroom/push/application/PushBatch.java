package com.oneul.shareroom.push.application;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.WebPushSender.Result;

/** A bounded pass. Each durable claim belongs to a running worker, never to an in-memory backlog. */
interface PushBatch {
    void runBatch(BooleanSupplier running, Consumer<Result> observe) throws InterruptedException;

    default void poll() {
        try {
            runBatch(() -> !Thread.currentThread().isInterrupted(), ignored -> {});
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        }
    }
}
