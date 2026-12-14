package com.oneul.shareroom.support;

import java.time.Clock;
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
    }

    public record Day(LocalDate date, long active, long entries) {}
    public record Source(Channel channel, long entries) {}
    public record Report(UUID viewerId, Instant asOf, Instant startedAt, Instant lastFailure,
                         long dau, long wau, long mau, long repeatWeekly, List<Day> days, List<Source> sources) {}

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
        return new Report(viewerId, now, since, lastFailure.get(), counts[0], counts[1], counts[2],
                counts[3], days, sources);
    }
}
