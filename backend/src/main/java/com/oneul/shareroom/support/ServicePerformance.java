package com.oneul.shareroom.support;

import java.time.Clock;
import jakarta.servlet.http.HttpSession;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ServicePerformance {
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    private final JdbcTemplate db;
    private final Clock clock;
    private final AtomicReference<Instant> lastFailure = new AtomicReference<>();

    ServicePerformance(JdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public enum Channel { GOOGLE, NAVER, BING, CHATGPT, GEMINI, PERPLEXITY, COPILOT, CLAUDE,
        GITHUB, SOCIAL, INVITE, ANDROID, GUIDE, OTHER, DIRECT }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), SEOUL);
    }

    void recordActivity(UUID account) {
        // Lock against concurrent account erasure, including a late completion after logout.
        measure(() -> db.update("""
                INSERT INTO service_active_days(activity_day, account_id)
                SELECT ?, id FROM accounts WHERE id = ? AND deleted_at IS NULL FOR SHARE
                ON CONFLICT DO NOTHING
                """, today(), account));
    }

    void recordEntry(Channel channel) {
        measure(() -> db.update("""
                INSERT INTO service_entries(entry_day, channel, visits) VALUES (?, ?, 1)
                ON CONFLICT (entry_day, channel) DO UPDATE SET visits = service_entries.visits + 1
                """, today(), channel.name()));
    }

    private static final String VISIT = "signupWindowStart";
    private static final long WINDOW_MILLIS = 30 * 60_000L;

    void startVisit(HttpSession session) {
        measure(() -> {
            long now = clock.millis();
            if (session.getAttribute(VISIT) instanceof Long start && now - start < WINDOW_MILLIS) return;
            db.update("""
                    INSERT INTO service_signup_days(entry_day, sessions) VALUES (?, 1)
                    ON CONFLICT (entry_day) DO UPDATE SET sessions = service_signup_days.sessions + 1
                    """, LocalDate.ofInstant(Instant.ofEpochMilli(now), SEOUL));
            session.setAttribute(VISIT, now);
        });
    }

    public void finishVisit(HttpSession session, boolean created) {
        measure(() -> {
            Object marker = session.getAttribute(VISIT);
            session.removeAttribute(VISIT);
            if (!(marker instanceof Long start) || !created) return;
            long elapsed = clock.millis() - start;
            if (elapsed < 0 || elapsed >= WINDOW_MILLIS) return;
            db.update("UPDATE service_signup_days SET signups = signups + 1 WHERE entry_day = ?",
                    LocalDate.ofInstant(Instant.ofEpochMilli(start), SEOUL));
        });
    }

    private void measure(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException failure) {
            Instant now = clock.instant();
            Instant previous = lastFailure.getAndSet(now);
            if (previous == null || previous.isBefore(now.minusSeconds(60))) {
                LoggerFactory.getLogger(ServicePerformance.class).warn("Performance sample unavailable ({})",
                        failure.getClass().getSimpleName());
            }
        }
    }

    @Scheduled(cron = "0 17 * * * *", zone = "Asia/Seoul")
    public void prune() {
        LocalDate cutoff = today().minusDays(29);
        db.update("DELETE FROM service_active_days WHERE activity_day < ?", cutoff);
        db.update("DELETE FROM service_entries WHERE entry_day < ?", cutoff);
        db.update("DELETE FROM service_signup_days WHERE entry_day < ?", cutoff);
    }

    public record Day(LocalDate date, long active, long entries) {}
    public record Source(Channel channel, long entries) {}
    public record Conversion(Instant startedAt, long sessions, long signups) {}
    public record Retention(int offsetDays, LocalDate firstSignup, LocalDate lastSignup,
                            long eligible, long retained) {}
    public record Report(UUID viewerId, Instant asOf, Instant startedAt, Instant lastFailure,
                         long dau, long wau, long mau, long repeatWeekly, List<Day> days, List<Source> sources,
                         Conversion conversion, List<Retention> retention) {}

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(UUID viewerId, int range) {
        var now = clock.instant();
        var end = LocalDate.ofInstant(now, SEOUL);
        var start = end.minusDays(range - 1L);
        var since = db.queryForObject("SELECT started_at FROM service_measurement", java.sql.Timestamp.class).toInstant();
        var counts = db.queryForObject("""
                SELECT count(*) FILTER (WHERE last_day = ?), count(*) FILTER (WHERE weekly > 0),
                       count(*), count(*) FILTER (WHERE weekly >= 2)
                FROM (SELECT account_id, max(activity_day) last_day,
                             count(*) FILTER (WHERE activity_day >= ?) weekly
                      FROM service_active_days WHERE activity_day BETWEEN ? AND ? GROUP BY account_id) accounts_by_day
                """, (r,n) -> new long[]{r.getLong(1), r.getLong(2), r.getLong(3), r.getLong(4)},
                end, end.minusDays(6), end.minusDays(29), end);
        var days = db.query("""
                WITH visits AS (SELECT entry_day, sum(visits) amount FROM service_entries
                                 WHERE entry_day BETWEEN ? AND ? GROUP BY entry_day),
                     activity AS (SELECT activity_day, count(*) amount FROM service_active_days
                                  WHERE activity_day BETWEEN ? AND ? GROUP BY activity_day)
                SELECT day, coalesce(a.amount,0), coalesce(v.amount,0)
                FROM (SELECT ?::date + i AS day FROM generate_series(0, ?::int - 1) i) calendar
                LEFT JOIN activity a ON a.activity_day = day LEFT JOIN visits v ON v.entry_day = day
                WHERE day >= ? ORDER BY day
                """, (r,n) -> new Day(r.getObject(1,LocalDate.class),r.getLong(2),r.getLong(3)),
                start, end, start, end, start, range, LocalDate.ofInstant(since, SEOUL));
        var sources = db.query("""
                SELECT channel, sum(visits) FROM service_entries WHERE entry_day BETWEEN ? AND ?
                GROUP BY channel ORDER BY sum(visits) DESC, channel
                """, (r,n) -> new Source(Channel.valueOf(r.getString(1)),r.getLong(2)), start, end);
        var conversion = db.queryForObject("""
                SELECT signup_started_at, coalesce(sum(sessions),0), coalesce(sum(signups),0)
                FROM service_measurement LEFT JOIN service_signup_days ON entry_day BETWEEN ? AND ?
                GROUP BY signup_started_at
                """, (r,n) -> new Conversion(r.getTimestamp(1).toInstant(), r.getLong(2), r.getLong(3)), start, end);
        // Four complete weeks of return dates fit in the existing 30-day activity window.
        // Do not count a cohort before tracking began, or a return date still in progress.
        var retention = db.query("""
                WITH cohorts AS (
                    SELECT d, greatest(?::date, ?::date - 28 - d) AS first_day, ?::date - 1 - d AS last_day
                    FROM (VALUES (1), (7), (30)) offsets(d)
                )
                SELECT d, first_day, last_day, count(a.id), count(v.account_id)
                FROM cohorts
                LEFT JOIN accounts a ON a.deleted_at IS NULL
                     AND a.created_at >= (first_day::timestamp AT TIME ZONE 'Asia/Seoul')
                     AND a.created_at < ((last_day + 1)::timestamp AT TIME ZONE 'Asia/Seoul')
                     AND a.created_at >= ?
                LEFT JOIN service_active_days v ON v.account_id = a.id
                     AND v.activity_day = (a.created_at AT TIME ZONE 'Asia/Seoul')::date + d
                GROUP BY d, first_day, last_day ORDER BY d
                """, (r,n) -> new Retention(r.getInt(1), r.getObject(2,LocalDate.class),
                r.getObject(3,LocalDate.class), r.getLong(4), r.getLong(5)),
                LocalDate.ofInstant(since, SEOUL), end, end, java.sql.Timestamp.from(since));
        return new Report(viewerId, now, since, lastFailure.get(), counts[0], counts[1], counts[2],
                counts[3], days, sources, conversion, retention);
    }
}
