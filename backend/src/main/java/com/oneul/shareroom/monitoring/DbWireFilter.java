package com.oneul.shareroom.monitoring;

import java.io.IOException;
import java.util.EnumMap;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import static com.oneul.shareroom.monitoring.DbWire.Operation.*;

/** Wrap Spring Session and the security chain. Never put arbitrary route labels in logs. */
@Component
@Profile("(pilot | db-wire) & !no-db-wire")
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
final class DbWireFilter extends OncePerRequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(DbWireFilter.class);
    private final EnumMap<DbWire.Operation, Totals> last = new EnumMap<>(DbWire.Operation.class);
    private long previous = System.nanoTime();

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        var prior = DbWire.begin(classify(request.getMethod(), path));
        try {
            chain.doFilter(request, response);
        } finally {
            DbWire.restore(prior);
        }
    }

    static DbWire.Operation classify(String method, String path) {
        boolean get = "GET".equals(method);
        boolean post = "POST".equals(method);
        if (path.equals("/actuator/health")) return HEALTH;
        if (path.equals("/actuator/prometheus")) return METRICS;
        if (path.startsWith("/assets/")) return STATIC;
        if (path.startsWith("/oauth2/") || path.startsWith("/login/")) return LOGIN;
        if (!path.startsWith("/api/")) return WEB;
        if (path.equals("/api/csrf")) return CSRF;
        if (path.equals("/api/me") || path.equals("/api/logout")) return ACCOUNT;
        if (path.equals("/api/friends/entry")) return ENTRY;
        if (path.equals("/api/today/panels")) return PANELS;
        if (post && path.equals("/api/planner/tasks")) return TASK_CREATE;
        if (path.equals("/api/planner/tasks") || path.startsWith("/api/planner/tasks/")
                || path.startsWith("/api/today/tasks/")) return get ? TASK_READ : TASK_WRITE;
        if (path.startsWith("/api/today/") || path.equals("/api/today")) return TODAY;
        if (path.startsWith("/api/planner/")) return PLANNER;
        if (path.startsWith("/api/ai/")) return AI;
        if (path.equals("/api/files") || path.startsWith("/api/files/") || path.contains("/chat/files")
                || path.endsWith("/materials") || path.contains("/materials/")) return FILES;
        if (path.startsWith("/api/friends/") || path.startsWith("/api/teams/")) {
            if (path.endsWith("/chat/live")) return CHAT_CONNECT;
            if (path.endsWith("/chat") && (post || get)) return post ? CHAT_SEND : CHAT_READ;
            if (path.endsWith("/meetings") || path.contains("/meetings/")) return MEETINGS;
        }
        if (path.equals("/api/friends") || path.startsWith("/api/friends/")) return FRIENDS;
        if (path.equals("/api/teams") || path.startsWith("/api/teams/")) return TEAMS;
        return OTHER_API;
    }

    private record Totals(long requests, long sent, long received) {
        static final Totals ZERO = new Totals(0, 0, 0);
    }

    // Delta of monotone sums, not sumThenReset: concurrent IO can land in the next window but is not lost.
    synchronized String sample() {
        long now = System.nanoTime();
        var line = new StringBuilder("db_wire sockets=").append(DbWire.sockets.sum())
                .append(" elapsed_ms=").append(TimeUnit.NANOSECONDS.toMillis(now - previous));
        previous = now;
        for (var op : DbWire.Operation.values()) {
            var before = last.getOrDefault(op, Totals.ZERO);
            var current = new Totals(op.requests.sum(), op.sent.sum(), op.received.sum());
            if (before.equals(current)) continue;
            last.put(op, current);
            line.append(' ').append(op.name()).append('=').append(current.requests - before.requests)
                    .append('/').append(current.sent - before.sent)
                    .append('/').append(current.received - before.received);
        }
        return line.toString();
    }

    @Scheduled(initialDelay = 15_000, fixedDelay = 60_000)
    void report() {
        LOG.info("{}", sample());
    }
}
