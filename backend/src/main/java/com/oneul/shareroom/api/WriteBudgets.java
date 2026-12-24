package com.oneul.shareroom.api;

import java.util.UUID;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Admission for new authenticated work. Each check runs in the caller's READ COMMITTED
 * transaction, after authorization and idempotency lookup, before irreversible effects.
 * Existing V48 rows are the ledger across instances. No per-user metric labels.
 */
@Component
@EnableConfigurationProperties(WriteBudgets.Policy.class)
public class WriteBudgets {
    enum Mode { OFF, OBSERVE, ENFORCE }

    @ConfigurationProperties("shareroom.budgets")
    record Policy(@DefaultValue("OBSERVE") Mode ai, @DefaultValue("OBSERVE") Mode files,
                  @DefaultValue("OBSERVE") Mode chat, @DefaultValue("OBSERVE") Mode calls,
                  @DefaultValue("4") int pendingJobs, @DefaultValue("20") int jobsPerDay,
                  @DefaultValue("52428800") long bytesPerMinute, @DefaultValue("60") int messagesPerMinute,
                  @DefaultValue("5") int activeCalls, @DefaultValue("45") int messagesPerDestination) {
        Policy {
            if (pendingJobs < 1 || jobsPerDay < 1 || bytesPerMinute < 1 || messagesPerMinute < 1
                    || activeCalls < 1 || messagesPerDestination < 1)
                throw new IllegalArgumentException("Write budgets must be positive");
        }
    }

    private final JdbcTemplate db;
    private final MeterRegistry metrics;
    private final Policy policy;

    WriteBudgets(JdbcTemplate db, MeterRegistry metrics, Policy policy) {
        this.db = db;
        this.metrics = metrics;
        this.policy = policy;
    }

    // A collision may delay a concurrent admission, but never shares user counts.
    // No waiting for cross-node locks while holding a team or room lock.
    private void acquire(UUID actor, int scope, String feature, Mode mode) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("Budget checks must be transactional");
        if (mode == Mode.ENFORCE && !Boolean.TRUE.equals(db.queryForObject(
                "SELECT pg_try_advisory_xact_lock(?, hashtext(?))", Boolean.class, scope, actor.toString())))
            report(feature, mode, true, 1);
    }

    private void report(String feature, Mode mode, boolean over, int retry) {
        String result = !over ? "allowed" : mode == Mode.OBSERVE ? "would_limit" : "limited";
        metrics.counter("shareroom.write.admissions", "feature", feature, "result", result).increment();
        if (over && mode == Mode.ENFORCE) throw new Limited(retry);
    }

    // New requests and accepted manual retries share one allowance. Hiding/deleting
    // an AI job cannot reset it. Never use the account, request or target as a label.
    void ai(UUID actor) {
        if (policy.ai == Mode.OFF) return;
        acquire(actor, 7101, "ai", policy.ai);
        int pending = db.queryForObject("""
                SELECT count(*) FROM ai_jobs WHERE owner_id=? AND status IN ('PENDING','RUNNING')
                """, Integer.class, actor);
        record("ai_queue", pending);
        report("ai_queue", policy.ai, pending >= policy.pendingJobs, 10);
        int starts = db.queryForObject("""
                SELECT count(*) FROM write_requests WHERE actor_id=?
                  AND operation IN ('startAiJob','retryAiJob')
                  AND created_at >= date_trunc('day',statement_timestamp(),'Asia/Seoul')
                """, Integer.class, actor);
        record("ai_daily", starts);
        int seconds = 1;
        if (starts > policy.jobsPerDay) {
            seconds = db.queryForObject("""
                    SELECT greatest(1, ceil(extract(epoch FROM (
                        date_trunc('day',statement_timestamp(),'Asia/Seoul')
                        + interval '24 hours' - statement_timestamp()))))::int
                    """, Integer.class);
        }
        report("ai_daily", policy.ai, starts > policy.jobsPerDay, seconds);
    }

    private void record(String feature, long count) {
        metrics.summary("shareroom.write.usage", "feature", feature).record(count);
    }

    void chat(UUID actor, String operation, UUID room) {
        if (policy.chat == Mode.OFF) return;
        acquire(actor, 7102, "chat", policy.chat);
        // A cheer claims the friendship itself, so it already counts at its destination.
        // Chat and invitation claims refer to a message that has not been inserted yet.
        boolean cheer = operation.equals("sendFriendCheer");
        boolean direct = cheer || operation.equals("postFriendChat");
        String target = switch (operation) {
            case "postTeamChat" -> "SELECT 1 FROM team_chat_messages WHERE id=r.id AND team_id=?";
            case "postFriendChat", "sendFriendCheer" -> "SELECT 1 FROM friend_chat_messages WHERE id=r.id AND friendship_id=?";
            case "postMeetingChat" -> "SELECT 1 FROM meeting_chat_messages WHERE id=r.id AND meeting_id=?";
            default -> throw new IllegalArgumentException("Unknown chat scope");
        };
        var counts = db.queryForMap("""
                WITH recent AS (
                    SELECT operation, (result_resource_ids->>0)::uuid AS id
                    FROM write_requests WHERE actor_id=?
                      AND operation IN ('postFriendChat','postTeamChat','postMeetingChat','sendFriendCheer')
                      AND created_at > statement_timestamp() - interval '1 minute'
                )
                SELECT count(*) AS total, ? + count(*) FILTER (
                    WHERE (operation=? AND EXISTS (%s))
                       OR (? AND operation='sendFriendCheer' AND r.id=?)) AS destination FROM recent r
                """.formatted(target), actor, cheer ? 0 : 1, direct ? "postFriendChat" : operation, room, direct, room);
        long total = ((Number)counts.get("total")).longValue();
        long destination = ((Number)counts.get("destination")).longValue();
        record("chat", total);
        record("chat_destination", destination);
        report("chat", policy.chat, total > policy.messagesPerMinute, 60);
        report("chat_destination", policy.chat, destination > policy.messagesPerDestination, 60);
    }

    void files(UUID actor, int size) {
        if (size == 0 || policy.files == Mode.OFF) return;
        acquire(actor, 7103, "files", policy.files);
        // Resolve through the original actor, including replacements uploaded by another manager.
        long used = db.queryForObject("""
                WITH recent AS (
                    SELECT operation, (result_resource_ids->>0)::uuid AS id
                    FROM write_requests WHERE actor_id=?
                      AND operation IN ('uploadFile','replaceFileVersion','postFriendChat','postTeamChat','postMeetingChat')
                      AND created_at > statement_timestamp() - interval '1 minute'
                )
                SELECT coalesce(sum(bytes),0) FROM (
                    SELECT f.size AS bytes FROM recent r JOIN file_assets f ON f.id=r.id
                        WHERE operation IN ('uploadFile','replaceFileVersion')
                    UNION ALL SELECT a.byte_count FROM recent r JOIN chat_attachments a
                        ON a.friend_message_id=r.id WHERE operation='postFriendChat'
                    UNION ALL SELECT a.byte_count FROM recent r JOIN chat_attachments a
                        ON a.team_message_id=r.id WHERE operation='postTeamChat'
                    UNION ALL SELECT a.byte_count FROM recent r JOIN chat_attachments a
                        ON a.meeting_message_id=r.id WHERE operation='postMeetingChat'
                ) sizes
                """, Long.class, actor);
        record("file_bytes", used + size);
        report("files", policy.files, used > policy.bytesPerMinute - size, 60);
    }

    public void call(UUID actor) {
        if (policy.calls == Mode.OFF) return;
        acquire(actor, 7104, "calls", policy.calls);
        int peers = db.queryForObject("SELECT count(*) FROM active_meeting_media_peers WHERE account_id=?",
                Integer.class, actor);
        record("calls", peers + 1L);
        report("calls", policy.calls, peers >= policy.activeCalls, 20);
    }

    public static final class Limited extends RuntimeException {
        final int retrySeconds;
        public Limited(int seconds) {
            super("요청이 많아요. " + seconds + "초 후 다시 시도해 주세요.");
            this.retrySeconds = seconds;
        }
    }
}
