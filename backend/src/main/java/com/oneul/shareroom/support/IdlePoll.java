package com.oneul.shareroom.support;

import java.util.concurrent.TimeUnit;

/**
 * Hand off an empty queue to the shared one-second probe. Every new candidate
 * wakes the original worker immediately. When busy, or when the shared probe
 * stalls, the worker keeps its own independent fixed-delay poll.
 */
public final class IdlePoll {
    private static final long FRESH = TimeUnit.MILLISECONDS.toNanos(1250);
    private boolean idle;
    private long sampledAt;

    /** True only on transition back to the independent worker. */
    public synchronized boolean observe(boolean candidate, long startedAt) {
        boolean wake = idle && candidate;
        idle = !candidate;
        sampledAt = startedAt;
        return wake;
    }

    public synchronized boolean covered(long now) {
        return idle && now - sampledAt >= 0 && now - sampledAt < FRESH;
    }
}
