package com.oneul.shareroom.support;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Process-local minute buckets. No paths, request contents or identifiers are retained. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class ApiTraffic extends OncePerRequestFilter {
    private static final int MINUTES = 60;
    private final Clock clock;
    private final Instant startedAt;
    private final Minute[] slots = new Minute[MINUTES];

    ApiTraffic(Clock clock) {
        this.clock = clock;
        startedAt = clock.instant();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        return !path.startsWith("/api/") || path.startsWith("/api/operator/") || path.endsWith("/events");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long start = System.nanoTime();
        boolean completed = false;
        try {
            chain.doFilter(request, response);
            completed = true;
        } finally {
            if (!request.isAsyncStarted()) {
                int status = completed || response.getStatus() >= 400 ? response.getStatus() : 500;
                record(clock.instant(), status, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }
        }
    }

    private static int index(Instant minute) {
        return Math.floorMod(Math.floorDiv(minute.getEpochSecond(), 60), MINUTES);
    }

    synchronized void record(Instant at, int status, long elapsed) {
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        int index = index(minute);
        Minute row = slots[index];
        if (row != null && row.at().isAfter(minute)) return;
        if (row == null || !row.at().equals(minute)) row = new Minute(minute, 0, 0, 0, 0);
        slots[index] = new Minute(minute, row.requests() + 1,
                row.clientErrors() + (status >= 400 && status < 500 ? 1 : 0),
                row.serverErrors() + (status >= 500 ? 1 : 0), row.totalMillis() + elapsed);
    }

    synchronized Report report(Instant now) {
        Instant end = now.truncatedTo(ChronoUnit.MINUTES);
        var rows = new ArrayList<Minute>(MINUTES);
        for (int offset = MINUTES - 1; offset >= 0; offset--) {
            Instant minute = end.minus(offset, ChronoUnit.MINUTES);
            if (minute.isBefore(startedAt.truncatedTo(ChronoUnit.MINUTES))) continue;
            Minute row = slots[index(minute)];
            rows.add(row != null && row.at().equals(minute) ? row : new Minute(minute, 0, 0, 0, 0));
        }
        return new Report(startedAt, rows);
    }

    record Report(Instant startedAt, List<Minute> minutes) {}
    record Minute(Instant at, long requests, long clientErrors, long serverErrors, long totalMillis) {}
}
