package com.oneul.shareroom.notice.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.notice.application.FriendCheer;
import com.oneul.shareroom.notice.application.Notices;
import com.oneul.shareroom.notice.infrastructure.InteractionQueries;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/interactions")
class InteractionController {
    private final JdbcTemplate db;

    private final Notices notices;

    InteractionController(JdbcTemplate db, Notices notices) {
        this.db = db;
        this.notices = notices;
    }

    record Item(UUID id, UUID eventId, String kind, UUID scopeId, UUID teamId, String label,
                Instant happenedAt, boolean unread, FriendCheer cheer, boolean teamInvitation) {}
    record Inbox(UUID viewer, List<Item> items) {}

    @GetMapping
    ResponseEntity<Inbox> list(@AuthenticationPrincipal AccountOidcUser user) {
        var viewer = user.getAccountId();
        var items = db.query("""
                SELECT id,event_id,kind,scope_id,team_id,label,happened_at,read_at,friendship_id, %s
                FROM current_interactions i WHERE account_id=? ORDER BY happened_at DESC
                """.formatted(InteractionQueries.FRIEND_INVITATION), (r,n) -> {
            UUID scope = r.getObject("scope_id", UUID.class);
            UUID friendship = r.getObject("friendship_id", UUID.class);
            FriendCheer cheer = FriendCheer.fromScope(friendship, scope);
            return new Item(r.getObject("id", UUID.class), r.getObject("event_id", UUID.class),
                    r.getString("kind"), cheer == null ? scope : friendship, r.getObject("team_id", UUID.class),
                    r.getString("label"), r.getTimestamp("happened_at").toInstant(), r.getTimestamp("read_at") == null,
                    cheer, r.getBoolean("invitation"));
        }, viewer);
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(new Inbox(viewer,items));
    }

    @PostMapping("/{id}/read/{event}")
    ResponseEntity<Void> read(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id,
                              @PathVariable UUID event) {
        // Before a room's first new delivery, preserve the one unread chat known to the old
        // inbox. Take the same unique claim as a concurrent delivery before locking the inbox.
        if (!Boolean.TRUE.equals(db.queryForObject("""
                WITH target AS (
                    SELECT id,event_id,account_id,kind,scope_id,friendship_id,read_at
                    FROM current_interactions WHERE id=? AND event_id=? AND account_id=?
                ), first_delivery AS (
                    INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
                    SELECT account_id,'startFriendChatUnread',friendship_id,sha256(uuid_send(friendship_id)),
                           jsonb_build_array(event_id)
                    FROM target WHERE kind='FRIEND' AND scope_id=friendship_id AND read_at IS NULL
                    ON CONFLICT (actor_id,operation,request_key) DO NOTHING
                    RETURNING (result_resource_ids->>0)::uuid AS event_id
                ), seen AS (
                    UPDATE interaction_inbox i SET read_at=coalesce(i.read_at,clock_timestamp())
                    FROM target c WHERE c.id=i.id
                      AND i.event_id=coalesce((SELECT event_id FROM first_delivery),c.event_id)
                    RETURNING i.id,i.event_id
                ), canceled AS (
                    UPDATE interaction_push p SET pending=false
                    FROM seen s WHERE p.notice_id=s.id AND p.event_id=s.event_id AND p.pending
                )
                SELECT EXISTS (SELECT 1 FROM seen)
                """, Boolean.class, id, event, user.getAccountId()))) throw new ApiFailure(ApiFailure.Reason.NOT_FOUND);
        return ResponseEntity.noContent().build();
    }

    @PostMapping("/read-chat/{event}")
    ResponseEntity<Void> readChat(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID event,
                                  @RequestHeader(value = "X-Inbox-Count", required = false) String includeCount) {
        // A superseded message advances the recipient's read position but must not clear a
        // newer inbox notification. Generic inbox reads and cheers never create chat receipts.
        db.update("""
                WITH receipt AS (
                    INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
                    SELECT viewer.id,'readFriendChat',m.id,sha256(uuid_send(m.id)),jsonb_build_array(m.id)
                    FROM friend_chat_messages m JOIN friendships f ON f.id=m.friendship_id
                    CROSS JOIN (SELECT ?::uuid AS id) viewer
                    WHERE m.id=? AND f.accepted_at IS NOT NULL AND f.ended_at IS NULL
                      AND ((f.sender=viewer.id AND f.recipient=m.author_id)
                        OR (f.recipient=viewer.id AND f.sender=m.author_id))
                    ON CONFLICT (actor_id,operation,request_key) DO NOTHING
                ), seen AS (
                    UPDATE interaction_inbox i SET read_at=clock_timestamp()
                    FROM current_interactions c
                    WHERE c.id=i.id AND i.account_id=? AND i.event_id=? AND i.read_at IS NULL
                      AND (i.kind IN ('TEAM','MEETING') OR (i.kind='FRIEND' AND i.scope_id=i.friendship_id))
                    RETURNING i.id,i.event_id
                )
                UPDATE interaction_push p SET pending=false
                FROM seen s WHERE p.notice_id=s.id AND p.event_id=s.event_id AND p.pending
                """, user.getAccountId(), event, user.getAccountId(), event);
        if ("1".equals(includeCount)) {
            var count = notices.unreadCount(user.getAccountId());
            return ResponseEntity.noContent().header("Cache-Control", PRIVATE_NO_STORE)
                    .header("X-Inbox-Viewer", count.viewer().toString())
                    .header("X-Inbox-Count", Long.toString(count.interactions() + count.notices())).build();
        }
        return ResponseEntity.noContent().build();
    }

    @Scheduled(cron="0 11 * * * *")
    void clean() {
        db.update("DELETE FROM interaction_inbox WHERE happened_at <= now() - interval '30 days'");
    }
}
