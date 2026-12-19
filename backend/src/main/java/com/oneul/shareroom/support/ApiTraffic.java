package com.oneul.shareroom.support;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import java.util.concurrent.TimeUnit;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/** Recent minute buckets and durable per-process totals. No paths, request contents or identifiers are retained. */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
class ApiTraffic extends OncePerRequestFilter {
    private static final int MINUTES = 60;
    private final Clock clock;
    private final Minute[] slots = new Minute[MINUTES];

    private final UUID instance = UUID.randomUUID();
    private final JdbcTemplate db;
    private Minute totals; // Starts at the first measured request.
    private volatile long flushed;

    ApiTraffic(Clock clock) { this(clock, null); }

    // Measure HTTP traffic on wall time, independent of the business clock.
    // A request may finish after the session or scheduling context that served it.
    @Autowired
    ApiTraffic(JdbcTemplate db) { this(Clock.systemUTC(), db); }

    ApiTraffic(Clock clock, JdbcTemplate db) {
        this.db = db;
        this.clock = clock;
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
        if (totals == null) totals = new Minute(at,0,0,0,0);
        totals = new Minute(totals.at(),totals.requests()+1,
                totals.clientErrors() + (status >= 400 && status < 500 ? 1 : 0),
                totals.serverErrors() + (status >= 500 ? 1 : 0), totals.totalMillis()+elapsed);
        Instant minute = at.truncatedTo(ChronoUnit.MINUTES);
        int index = index(minute);
        Minute row = slots[index];
        if (row != null && row.at().isAfter(minute)) return;
        if (row == null || !row.at().equals(minute)) row = new Minute(minute, 0, 0, 0, 0);
        slots[index] = new Minute(minute, row.requests() + 1,
                row.clientErrors() + (status >= 400 && status < 500 ? 1 : 0),
                row.serverErrors() + (status >= 500 ? 1 : 0), row.totalMillis() + elapsed);
    }

    private synchronized Minute snapshot() { return totals; }

    // Replace a snapshot instead of incrementing counters on retry. Never block request recording on I/O.
    @PreDestroy
    @Scheduled(fixedDelay = 10000)
    void persist() {
        var row = snapshot();
        if (db == null || row == null || row.requests() == flushed) return;
        db.update("""
                INSERT INTO api_traffic_totals VALUES (?,?,?,?,?,?)
                ON CONFLICT(instance) DO UPDATE SET requests=excluded.requests,client_errors=excluded.client_errors,
                    server_errors=excluded.server_errors,total_millis=excluded.total_millis
                WHERE api_traffic_totals.requests < excluded.requests
                """, instance,java.sql.Timestamp.from(row.at()),row.requests(),row.clientErrors(),row.serverErrors(),row.totalMillis());
        flushed = row.requests();
    }

    private Minute lifetime(Minute local) {
        if (db == null) return local;
        return db.queryForObject("""
                SELECT min(started_at),sum(requests),sum(client_errors),sum(server_errors),sum(total_millis)
                FROM api_traffic_totals WHERE instance <> ?
                """, (r,n) -> new Minute(r.getTimestamp(1) == null || local.at().isBefore(r.getTimestamp(1).toInstant())
                        ? local.at() : r.getTimestamp(1).toInstant(),
                r.getLong(2)+local.requests(),r.getLong(3)+local.clientErrors(),
                r.getLong(4)+local.serverErrors(),r.getLong(5)+local.totalMillis()), instance);
    }

    Report report(Instant now) {
        var local = snapshot();
        if (local == null) local = new Minute(now,0,0,0,0);
        return new Report(local.at(), recent(now,local.at()), lifetime(local));
    }

    private synchronized List<Minute> recent(Instant now, Instant startedAt) {
        Instant end = now.truncatedTo(ChronoUnit.MINUTES);
        var rows = new ArrayList<Minute>(MINUTES);
        for (int offset = MINUTES - 1; offset >= 0; offset--) {
            Instant minute = end.minus(offset, ChronoUnit.MINUTES);
            if (minute.isBefore(startedAt.truncatedTo(ChronoUnit.MINUTES))) continue;
            Minute row = slots[index(minute)];
            rows.add(row != null && row.at().equals(minute) ? row : new Minute(minute, 0, 0, 0, 0));
        }
        return rows;
    }

    record Report(Instant startedAt, List<Minute> minutes, Minute lifetime) {}
    record Minute(Instant at, long requests, long clientErrors, long serverErrors, long totalMillis) {}
}
