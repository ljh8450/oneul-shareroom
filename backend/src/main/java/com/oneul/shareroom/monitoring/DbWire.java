package com.oneul.shareroom.monitoring;

import java.util.concurrent.atomic.LongAdder;

/** Process-local counters. A connection can serve many operations, even in one minute. */
final class DbWire {
    private DbWire() {}

    enum Operation {
        BACKGROUND, HEALTH, METRICS, STATIC, LOGIN, CSRF, ACCOUNT, ENTRY, PANELS, TODAY,
        TASK_CREATE, TASK_READ, TASK_WRITE, PLANNER, CHAT_SEND, CHAT_READ, CHAT_CONNECT,
        FRIENDS, FILES, MEETINGS, TEAMS, AI, OTHER_API, WEB;

        final LongAdder requests = new LongAdder();
        final LongAdder sent = new LongAdder();
        final LongAdder received = new LongAdder();
    }

    static final LongAdder sockets = new LongAdder();
    private static final ThreadLocal<Operation> active = new ThreadLocal<>();

    static Operation current() {
        var op = active.get();
        return op == null ? Operation.BACKGROUND : op;
    }

    static Operation begin(Operation op) {
        var previous = active.get();
        active.set(op);
        op.requests.increment();
        return previous;
    }

    static void restore(Operation previous) {
        if (previous == null) active.remove();
        else active.set(previous);
    }
}
