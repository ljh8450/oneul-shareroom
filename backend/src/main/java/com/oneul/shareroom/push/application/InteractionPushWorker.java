package com.oneul.shareroom.push.application;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.notice.application.FriendCheer;
import com.oneul.shareroom.notice.infrastructure.InteractionQueries;
import com.oneul.shareroom.push.infrastructure.PushMessage;
import com.oneul.shareroom.push.infrastructure.WebPushSender;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
public class InteractionPushWorker implements PushBatch {
    private final JdbcTemplate db;
    private final WebPushSender sender;

    public InteractionPushWorker(JdbcTemplate db, WebPushSender sender) {
        this.db = db;
        this.sender = sender;
    }

    private record Delivery(UUID notice, UUID event, UUID device, int attempts, Instant expires,
            WebPushSender.Subscription subscription, PushMessage message) {}

    private static PushMessage message(String kind, UUID friendship, UUID scope, boolean invitation, boolean congrats) {
        return switch (kind) {
            case "FRIEND_REQUEST" -> PushMessage.FRIEND_REQUEST;
            case "FRIEND_ACCEPTED" -> PushMessage.FRIEND_ACCEPTED;
            case "FRIEND" -> switch (FriendCheer.fromScope(friendship, scope)) {
                case CHEER -> PushMessage.FRIEND_CHEER;
                case CONGRATS -> PushMessage.FRIEND_CONGRATS;
                case null -> invitation ? PushMessage.TEAM_INVITE : PushMessage.FRIEND_CHAT;
            };
            case "TEAM" -> PushMessage.TEAM_CHAT;
            case "MEETING" -> PushMessage.MEETING_CHAT;
            case "CHEER" -> congrats ? PushMessage.TEAM_CONGRATS : PushMessage.TEAM_CHEER;
            default -> throw new IllegalStateException("Unsupported inbox kind");
        };
    }

    private static final String ACTIVE = """
            JOIN current_interactions i ON i.id=p.notice_id AND i.event_id=p.event_id
            JOIN push_subscriptions s ON s.id=p.subscription_id AND s.account_id=i.account_id
                 AND s.updated_at=p.registered_at AND s.revoked_at IS NULL
            WHERE i.read_at IS NULL AND i.happened_at > now() - interval '1 day'
            """;

    private static final String READY = "p.pending AND p.ready_at<=now() AND p.attempts < 4";

    @Override
    public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe) throws InterruptedException {
        // A short probe also avoids sending the large join on a cold connection
        // or a pooler without prepared statements. Never reuse a negative result.
        if (!db.query("SELECT 1 FROM interaction_push p WHERE " + READY + " LIMIT 1",
                ps -> {}, rows -> { return rows.next(); })) return;
        // A snapshot of candidates only. A slow first provider cannot consume the other devices' attempts.
        // Classify by server-owned IDs and fixed choices. Never load names or chat text into a push.
        var batch = db.query("""
                SELECT p.notice_id,p.event_id,p.subscription_id,i.happened_at + interval '1 day',
                       s.endpoint,s.p256dh,s.auth,p.attempts,i.kind,i.friendship_id,i.scope_id,
                       %s,
                       i.kind='CHEER' AND EXISTS (
                           SELECT 1 FROM team_cheers t WHERE t.id=i.event_id AND t.recipient=i.team_id
                             AND t.phrase='달성을 축하해요'
                       ) AS congratulations
                FROM interaction_push p
                """.formatted(InteractionQueries.FRIEND_INVITATION) + ACTIVE + " AND " + READY
                + " ORDER BY p.ready_at,p.notice_id,p.subscription_id LIMIT 12",
                ps -> {}, (r,n) -> new Delivery(r.getObject(1,UUID.class),r.getObject(2,UUID.class),
                r.getObject(3,UUID.class),r.getInt(8),r.getTimestamp(4).toInstant(),
                new WebPushSender.Subscription(r.getString(5),r.getString(6),r.getString(7)),
                message(r.getString("kind"),r.getObject("friendship_id",UUID.class),r.getObject("scope_id",UUID.class),
                        r.getBoolean("invitation"),r.getBoolean("congratulations"))));
        for (var item : batch) {
            if (!running.getAsBoolean()) return;
            var result = sender.sendNotice(item.subscription(), "notice-" + item.notice(), item.expires(), item.message(),
                    () -> running.getAsBoolean() && authorize(item));
            if (result.outcome() == WebPushSender.Outcome.CLAIM_LOST) continue;
            observe.accept(result);
            if ("NETWORK_ERROR".equals(result.error())) continue; // no definitive response
            if (result.outcome() == WebPushSender.Outcome.GONE) {
                db.update("""
                        UPDATE push_subscriptions s SET revoked_at=now(),updated_at=clock_timestamp()
                        FROM interaction_push p WHERE p.subscription_id=s.id AND s.updated_at=p.registered_at
                            AND p.notice_id=? AND p.event_id=? AND s.id=? AND s.revoked_at IS NULL
                        """,item.notice(),item.event(),item.device());
            }
            finish(item, result);
        }
    }

    private boolean authorize(Delivery item) {
        // Atomically claim ONE device immediately before transport. No time-based recovery after this
        // boundary: an unconfirmed request may already have been accepted. A new event resets the row.
        return db.update("""
                UPDATE interaction_push p SET pending=false, ready_at='infinity', attempts=p.attempts+1
                FROM current_interactions i, push_subscriptions s
                WHERE p.notice_id=? AND p.event_id=? AND p.subscription_id=? AND p.attempts=?
                  AND p.pending AND p.ready_at<=now() AND p.attempts<4
                  AND i.id=p.notice_id AND i.event_id=p.event_id AND i.read_at IS NULL
                  AND i.happened_at > now() - interval '1 day'
                  AND s.id=p.subscription_id AND s.account_id=i.account_id AND s.revoked_at IS NULL
                  AND s.updated_at=p.registered_at
                """, item.notice(), item.event(), item.device(), item.attempts()) == 1;
    }

    private void finish(Delivery item, WebPushSender.Result result) {
        if (result.outcome() == WebPushSender.Outcome.REJECTED
                && ("INVALID_SUBSCRIPTION_KEYS".equals(result.error()) || "PROVIDER_NOT_ALLOWED".equals(result.error()))) {
            // Local validation failed before authorize(). Do not overwrite another worker's claim.
            db.update("""
                    UPDATE interaction_push SET pending=false
                    WHERE notice_id=? AND event_id=? AND subscription_id=? AND attempts=? AND pending
                    """, item.notice(), item.event(), item.device(), item.attempts());
            return;
        }
        Timestamp retryAt = null;
        if (result.outcome() == WebPushSender.Outcome.RETRY && item.attempts() < 3) {
            Instant now = Instant.now();
            Instant backoff = now.plusSeconds(5L << item.attempts());
            Instant provider = ReminderWorker.retryAfter(result.retryAfter(), now);
            Instant next = provider.isAfter(backoff) ? provider : backoff;
            if (next.isBefore(item.expires())) retryAt = Timestamp.from(next);
        }
        db.update("""
                UPDATE interaction_push p SET ready_at=coalesce(?,now()),
                    pending=? AND EXISTS (SELECT 1 FROM interaction_inbox i
                        WHERE i.id=p.notice_id AND i.event_id=p.event_id AND i.read_at IS NULL)
                WHERE p.notice_id=? AND p.event_id=? AND p.subscription_id=? AND p.attempts=?
                    AND NOT p.pending AND p.ready_at='infinity'
                """, retryAt, retryAt != null, item.notice(), item.event(), item.device(), item.attempts()+1);
    }
}
