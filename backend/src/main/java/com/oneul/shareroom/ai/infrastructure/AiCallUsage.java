package com.oneul.shareroom.ai.infrastructure;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.Assert;

@Service
public class AiCallUsage {
    private final JdbcTemplate db;
    private final Clock clock;
    private final int limit;

    public AiCallUsage(JdbcTemplate db, Clock clock, @Value("${SHAREROOM_AI_DAILY_CALL_LIMIT:30}") int limit) {
        Assert.isTrue(limit >= 0, "AI daily call limit must be nonnegative");
        this.db = db;
        this.clock = clock;
        this.limit = limit;
    }

    public LocalDate today() {
        return dayOf(clock.instant());
    }

    public LocalDate dayOf(Instant instant) {
        return LocalDate.ofInstant(instant, ZoneId.of("Asia/Seoul"));
    }

    @Transactional
    public void reserve(String feature, String operation) {
        var day = today();
        if (limit == 0 || db.update("""
                INSERT INTO ai_api_days (usage_day, calls) VALUES (?, 1)
                ON CONFLICT (usage_day) DO UPDATE SET calls = ai_api_days.calls + 1
                WHERE ai_api_days.calls < ?
                """, day, limit) == 0) throw new LimitReached();
        db.update("""
                INSERT INTO ai_api_features (usage_day, feature, operation, calls) VALUES (?, ?, ?, 1)
                ON CONFLICT (usage_day, feature, operation) DO UPDATE SET calls = ai_api_features.calls + 1
                """, day, feature, operation);
    }

    public Report report(LocalDate date) {
        var day = date == null ? today() : date;
        var features = db.query("""
                SELECT feature, operation, calls FROM ai_api_features WHERE usage_day = ? ORDER BY feature, operation
                """, (row, n) -> new Feature(row.getString(1), row.getString(2), row.getInt(3)), day);
        return new Report(day, limit, features.stream().mapToInt(Feature::calls).sum(), features);
    }

    public record Feature(String feature, String operation, int calls) {}
    public record Report(LocalDate day, int currentDailyLimit, int total, List<Feature> features) {}
    public static class LimitReached extends RuntimeException {}
}
