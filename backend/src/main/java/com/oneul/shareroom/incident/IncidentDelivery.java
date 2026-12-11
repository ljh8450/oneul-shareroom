package com.oneul.shareroom.incident;

import java.time.Clock;
import java.time.Instant;

import static com.oneul.shareroom.incident.IncidentData.*;

final class IncidentDelivery {
    private final IncidentStore store;
    private final GitHubIssues github;
    private final Environment environment;
    private final Clock clock;

    IncidentDelivery(IncidentStore store, GitHubIssues github, Environment environment, Clock clock) {
        this.store = store;
        this.github = github;
        this.environment = environment;
        this.clock = clock;
    }

    boolean processNext() throws InterruptedException {
        var claim = store.claim(environment);
        if (claim.isEmpty()) return false;
        var work = claim.get();
        boolean checking = work.reconciling();
        var result = checking ? github.reconcile(work) : github.create(work.incident());
        Instant now = clock.instant();
        int attempt = checking ? work.checks() : work.incident().attemptCount();
        var delay = now.plusSeconds(Math.min(900, 30L << Math.min(5, Math.max(0, attempt - 1))));
        boolean exhausted = attempt >= (checking ? 3 : 5);
        State retry = checking ? State.CHECK : State.READY;
        State stop = checking ? State.MANUAL : State.BLOCKED;

        switch (result.outcome()) {
            case LINKED -> store.finish(work, State.LINKED, result.error(), now, result.link(), null);
            case REJECTED -> store.finish(work, stop, result.error(), now, null, null);
            case RETRY -> store.finish(work, exhausted ? stop : retry, result.error(), delay, null, null);
            case RATE_LIMIT -> {
                Instant until = result.retryAt().isAfter(delay) ? result.retryAt() : delay;
                store.finish(work, exhausted ? stop : retry, result.error(), until, null, until);
            }
            case UNCERTAIN -> store.finish(work, checking ? State.MANUAL : State.CHECK, result.error(),
                    checking ? now : now.plusSeconds(15), null, null);
        }
        return true;
    }
}
