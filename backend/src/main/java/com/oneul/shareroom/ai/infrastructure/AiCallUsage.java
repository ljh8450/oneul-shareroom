package com.oneul.shareroom.ai.infrastructure;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import org.springframework.transaction.annotation.Isolation;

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
        begin(feature, operation, "unknown");
    }

    @Transactional
    public UUID begin(String feature, String operation, String model) {
        return begin(feature, operation, model, null);
    }

    // A worker already holds its job lock. Serialize the short admission transaction across
    // instances, including the first transfer of the day. No lock spans provider I/O.
    @Transactional
    public UUID begin(String feature, String operation, String model, UUID job) {
        db.query("SELECT pg_advisory_xact_lock(hashtextextended('oneul:ai:admission', 0))", row -> {});
        Instant now = clock.instant();
        var day = dayOf(now);
        int required = job != null && "TRANSCRIPTION".equals(operation) ? 2 : 1;
        int held = db.queryForObject("""
                SELECT count(*) FROM ai_jobs
                WHERE status='RUNNING' AND leased_at >= now()-interval '3 minutes'
                  AND result->>'generationDay'=? AND id IS DISTINCT FROM ?::uuid
                """, Integer.class, day.toString(), job);
        // Hold one future generation slot per transcription. The attempt ledger still
        // counts only actual transfers. A future-day generation must qualify again.
        if (limit - held < required || db.update("""
                INSERT INTO ai_api_days (usage_day, calls) VALUES (?, 1)
                ON CONFLICT (usage_day) DO UPDATE SET calls = ai_api_days.calls + 1
                WHERE ai_api_days.calls <= ?
                """, day, limit - held - required) == 0) throw new LimitReached();
        if (job != null && db.update("""
                UPDATE ai_jobs SET result=(coalesce(result,'{}'::jsonb)-'generationDay')
                    || jsonb_strip_nulls(jsonb_build_object('transfer',?::text,'generationDay',?::text))
                WHERE id=? AND status='RUNNING' AND NOT jsonb_exists(coalesce(result,'{}'::jsonb),'transfer')
                """, operation, required == 2 ? day.toString() : null, job) != 1)
            throw new IllegalStateException("TRANSFER_NOT_ALLOWED");
        db.update("""
                INSERT INTO ai_api_features (usage_day, feature, operation, calls) VALUES (?, ?, ?, 1)
                ON CONFLICT (usage_day, feature, operation) DO UPDATE SET calls = ai_api_features.calls + 1
                """, day, feature, operation);
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO ai_call_attempts (id, usage_day, attempted_at, feature, operation, model)
                VALUES (?, ?, ?, ?, ?, ?)
                """, id, day, java.sql.Timestamp.from(now), feature, operation, model);
        return id;
    }

    public record Usage(Long inputTokens, Long outputTokens, Double audioSeconds) {}

    public void finish(UUID id, boolean success, Usage usage) {
        db.update("""
                UPDATE ai_call_attempts SET succeeded=?, input_tokens=?, output_tokens=?, audio_seconds=?
                WHERE id=? AND succeeded IS NULL
                """, success, usage.inputTokens(), usage.outputTokens(), usage.audioSeconds(), id);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Report report(LocalDate date) {
        var day = date == null ? today() : date;
        var features = db.query("""
                SELECT feature, operation, calls FROM ai_api_features WHERE usage_day = ? ORDER BY feature, operation
                """, (row, n) -> new Feature(row.getString(1), row.getString(2), row.getInt(3)), day);
        var breakdown = db.query("""
                SELECT feature, operation, model, count(*), count(*) FILTER (WHERE succeeded),
                       count(*) FILTER (WHERE NOT succeeded), sum(input_tokens), sum(output_tokens),
                       sum(audio_seconds), count(*) FILTER (WHERE input_tokens IS NULL
                            AND output_tokens IS NULL AND audio_seconds IS NULL)
                FROM ai_call_attempts WHERE usage_day = ?
                GROUP BY feature, operation, model ORDER BY feature, operation, model
                """, (r, n) -> new Breakdown(r.getString(1), r.getString(2), r.getString(3), r.getInt(4),
                r.getInt(5), r.getInt(6), r.getBigDecimal(7), r.getBigDecimal(8),
                r.getObject(9, Double.class), r.getInt(10)), day);
        var zone = ZoneId.of("Asia/Seoul");
        return new Report(day, limit, features.stream().mapToInt(Feature::calls).sum(), features,
                breakdown, clock.instant(), day.atStartOfDay(zone).toInstant(), day.plusDays(1).atStartOfDay(zone).toInstant());
    }

    public record Feature(String feature, String operation, int calls) {}
    public record Breakdown(String feature, String operation, String model, int attempts, int successes,
            int failures, java.math.BigDecimal inputTokens, java.math.BigDecimal outputTokens, Double audioSeconds, int missingUsage) {}
    public record Report(LocalDate day, int currentDailyLimit, int total, List<Feature> features,
            List<Breakdown> breakdown, Instant asOf, Instant fromUtc, Instant untilUtc) {}
    public static class LimitReached extends RuntimeException {}
}
