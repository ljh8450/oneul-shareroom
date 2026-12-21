package com.oneul.shareroom.notice.web;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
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

    InteractionController(JdbcTemplate db) { this.db = db; }

    record Item(UUID id, UUID eventId, String kind, UUID scopeId, UUID teamId, String label,
                Instant happenedAt, boolean unread) {}
    record Inbox(UUID viewer, List<Item> items) {}

    @GetMapping
    ResponseEntity<Inbox> list(@AuthenticationPrincipal AccountOidcUser user) {
        var viewer = user.getAccountId();
        var items = db.query("""
                SELECT id,event_id,kind,scope_id,team_id,label,happened_at,read_at
                FROM current_interactions WHERE account_id=? ORDER BY happened_at DESC
                """, (r,n) -> new Item(r.getObject(1,UUID.class),r.getObject(2,UUID.class),r.getString(3),
                r.getObject(4,UUID.class),r.getObject(5,UUID.class),r.getString(6),
                r.getTimestamp(7).toInstant(),r.getTimestamp(8)==null), viewer);
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(new Inbox(viewer,items));
    }

    @PostMapping("/{id}/read/{event}")
    ResponseEntity<Void> read(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID id,
                              @PathVariable UUID event) {
        if (!Boolean.TRUE.equals(db.queryForObject("""
                WITH seen AS (
                    UPDATE interaction_inbox i SET read_at=coalesce(i.read_at,clock_timestamp())
                    FROM current_interactions c WHERE c.id=i.id AND i.id=? AND i.event_id=? AND c.account_id=?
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
    ResponseEntity<Void> readChat(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID event) {
        // The rendered message may have been superseded while the chat was open.
        // Match the event on the row being updated, not just on the visibility view.
        db.update("""
                WITH seen AS (
                    UPDATE interaction_inbox i SET read_at=clock_timestamp()
                    FROM current_interactions c
                    WHERE c.id=i.id AND i.account_id=? AND i.event_id=? AND i.read_at IS NULL
                      AND i.kind IN ('FRIEND','TEAM','MEETING')
                    RETURNING i.id,i.event_id
                )
                UPDATE interaction_push p SET pending=false
                FROM seen s WHERE p.notice_id=s.id AND p.event_id=s.event_id AND p.pending
                """, user.getAccountId(), event);
        return ResponseEntity.noContent().build();
    }

    @Scheduled(cron="0 11 * * * *")
    void clean() {
        db.update("DELETE FROM interaction_inbox WHERE happened_at <= now() - interval '30 days'");
    }
}
