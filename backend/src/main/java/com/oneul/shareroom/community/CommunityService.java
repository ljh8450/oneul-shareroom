package com.oneul.shareroom.community;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.support.application.SupportTickets;
import com.oneul.shareroom.support.domain.Ticket;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.team.infrastructure.TeamRepository;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.community.Community.*;

@Service
@Transactional
class CommunityService {
    private final Clock clock;
    private final JdbcTemplate db;
    private final WriteRequests requests;
    private final TeamService teams;
    private final TeamRepository members;
    private final SupportTickets tickets;

    CommunityService(Clock clock, JdbcTemplate db, WriteRequests requests, TeamService teams,
                     TeamRepository members, SupportTickets tickets) {
        this.clock = clock;
        this.db = db;
        this.requests = requests;
        this.teams = teams;
        this.members = members;
        this.tickets = tickets;
    }

    public void publish(UUID actor, UUID key, Draft draft) {
        UUID id = UUID.randomUUID();
        if (replayed(actor, key, draft.toString(), id)) return;
        lockAccounts(actor, actor);
        if (draft.teamId() != null) teams.lockForLeader(draft.teamId(), actor);
        var now = now();
        if (count("SELECT count(*) FROM community_posts WHERE owner_id=? AND created_at > ?",
                actor, yesterday(now)) >= 4) throw new ApiFailure(VERSION_CONFLICT);
        db.update("""
                UPDATE community_posts SET closed_at=expires_at WHERE closed_at IS NULL AND expires_at<=?
                    AND (owner_id=? OR team_id=?)
                """, now, actor, draft.teamId());
        if (db.update("""
                INSERT INTO community_posts(id, owner_id, team_id, kind, topic, slot, rhythm, style, created_at, expires_at)
                VALUES (?,?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, id, actor, draft.teamId(), draft.kind().name(), draft.topic().name(), draft.slot().name(),
                draft.rhythm().name(), draft.style().name(), now, Timestamp.from(now.toInstant().plus(Duration.ofDays(7)))) != 1)
            throw new ApiFailure(VERSION_CONFLICT);
    }

    public void change(UUID actor, UUID key, UUID postId, Change change) {
        UUID id = UUID.randomUUID();
        if (replayed(actor, key, postId + "/" + change, id)) return;
        var post = db.query("SELECT owner_id,team_id FROM community_posts WHERE id=?",
                (r, i) -> new Target(postId, r.getObject(1, UUID.class), r.getObject(2, UUID.class), actor),
                postId).stream().findFirst().orElseThrow(CommunityService::missing);
        if ((change.action() == Action.CLOSE) != actor.equals(post.owner)) throw missing();
        var now = lock(post);
        switch (change.action()) {
            case CLOSE -> db.update("UPDATE community_posts SET closed_at=? WHERE id=?", now, postId);
            case BLOCK -> block(actor, post.owner, now);
            case FLAG -> flag(post, change.reason(), now);
            case APPLY -> {
                requireNewConnection(post);
                if (count("""
                        SELECT count(*) FROM community_applications
                        WHERE post_id=? AND status IN ('PENDING','APPROVED')
                        """, postId) >= 8 || count("""
                        SELECT count(*) FROM community_applications WHERE applicant_id=? AND created_at>?
                        """, actor, yesterday(now)) >= 6) throw new ApiFailure(VERSION_CONFLICT);
                if (db.update("""
                        INSERT INTO community_applications(id, post_id, applicant_id, intent, status, created_at, updated_at)
                        VALUES (?,?,?,?,'PENDING',?,?) ON CONFLICT DO NOTHING
                        """, id, postId, actor, change.intent().name(), now, now) != 1)
                    throw new ApiFailure(VERSION_CONFLICT);
            }
        }
    }

    public Result decide(UUID actor, UUID key, UUID id, Decision decision) {
        // A retry only acknowledges the earlier write. It can never resurrect a removed connection.
        if (replayed(actor, key, id + "/" + decision, id)) return new Result(null);
        var post = db.query("""
                SELECT p.id, p.owner_id, p.team_id, a.applicant_id
                FROM community_applications a JOIN community_posts p ON a.post_id=p.id WHERE a.id=?
                """, (r, n) -> new Target(r.getObject(1, UUID.class), r.getObject(2, UUID.class),
                r.getObject(3, UUID.class), r.getObject(4, UUID.class)), id)
                .stream().findFirst().orElseThrow(CommunityService::missing);
        boolean incoming = decision == Decision.APPROVE || decision == Decision.DECLINE || decision == Decision.BLOCK;
        if (!actor.equals(incoming ? post.owner : post.applicant)) throw missing();
        var now = lock(post);
        String status = db.queryForObject("SELECT status FROM community_applications WHERE id=? FOR UPDATE", String.class, id);
        boolean approved = "APPROVED".equals(status);
        if ((!approved && !"PENDING".equals(status)) || (decision == Decision.JOIN && !approved)
                || (decision == Decision.APPROVE && approved)) throw new ApiFailure(VERSION_CONFLICT);
        if (decision == Decision.BLOCK) {
            block(actor, post.applicant, now);
            return new Result(null);
        }
        if (decision == Decision.APPROVE || decision == Decision.JOIN) requireNewConnection(post);
        String next = switch (decision) {
            case APPROVE -> "APPROVED";
            case DECLINE -> "DECLINED";
            case WITHDRAW -> "WITHDRAWN";
            case JOIN -> "JOINED";
            case BLOCK -> throw new IllegalStateException();
        };
        db.update("UPDATE community_applications SET status=?, updated_at=? WHERE id=?", next, now, id);
        if (decision != Decision.JOIN) return new Result(null);
        if (post.team != null) {
            // Never mint an invitation or grant a role chosen by the requester.
            members.activateMembership(post.team, actor, now.toInstant());
            return new Result(post.team);
        }
        // Both people already confirmed. No intermediate friend-request notice or chat.
        UUID friendship = UUID.randomUUID();
        if (db.update("""
                INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                VALUES (?,?,?,?,?) ON CONFLICT DO NOTHING
                """, friendship, actor, post.owner, now, now) != 1) throw new ApiFailure(VERSION_CONFLICT);
        return new Result(friendship);
    }

    public void unblock(UUID actor, UUID key, UUID id) {
        if (replayed(actor, key, "unblock/" + id, id)) return;
        if (db.update("DELETE FROM community_blocks WHERE blocker_id=? AND id=?", actor, id) != 1) throw missing();
    }

    private void flag(Target post, Flag reason, Timestamp now) {
        if (reason != Flag.HIDE && count("""
                SELECT count(*) FROM community_flags WHERE reporter_id=? AND reason<>'HIDE' AND created_at>?
                """, post.applicant, yesterday(now)) >= 6) throw new ApiFailure(VERSION_CONFLICT);
        db.update("""
                INSERT INTO community_flags(post_id,reporter_id,reason,created_at) VALUES (?,?,?,?)
                """, post.id, post.applicant, reason.name(), now);
        db.update("""
                UPDATE community_applications SET status='WITHDRAWN', updated_at=?
                WHERE post_id=? AND applicant_id=? AND status IN ('PENDING','APPROVED')
                """, now, post.id, post.applicant);
        if (reason != Flag.HIDE) {
            String label = switch (reason) {
                case SPAM -> "광고·도배";
                case IMPERSONATION -> "사칭";
                case UNSAFE -> "위험한 행동";
                case HIDE -> throw new IllegalStateException();
            };
            tickets.create(post.applicant, UUID.randomUUID(), new Ticket.TicketWrite(null, null, Ticket.Category.OTHER,
                    "커뮤니티 모집글 신고", label + " · 모집글 번호 " + post.id));
        }
    }

    private void block(UUID actor, UUID peer, Timestamp now) {
        db.update("INSERT INTO community_blocks(id,blocker_id,blocked_id,created_at) VALUES (?,?,?,?)",
                UUID.randomUUID(), actor, peer, now);
        // Revocation survives unblocking. Existing teams and friendships are independent.
        db.update("""
                UPDATE community_applications a SET status='WITHDRAWN', updated_at=?
                FROM community_posts p WHERE a.post_id=p.id AND a.status IN ('PENDING','APPROVED')
                AND ((p.owner_id=? AND a.applicant_id=?) OR (p.owner_id=? AND a.applicant_id=?))
                """, now, actor, peer, peer, actor);
    }

    private record Target(UUID id, UUID owner, UUID team, UUID applicant) {}

    // Serialise both directions of a block, all decisions on this post and the leader check.
    private Timestamp lock(Target post) {
        lockAccounts(post.owner, post.applicant);
        if (post.team != null) teams.lockForLeader(post.team, post.owner);
        var expiry = db.queryForList("SELECT expires_at FROM community_posts WHERE id=? AND closed_at IS NULL FOR UPDATE",
                Timestamp.class, post.id);
        var now = now();
        if (expiry.isEmpty() || !expiry.getFirst().after(now) || count("""
                SELECT count(*) FROM community_blocks WHERE (blocker_id=? AND blocked_id=?) OR (blocker_id=? AND blocked_id=?)
                """, post.owner, post.applicant, post.applicant, post.owner) != 0
                || count("SELECT count(*) FROM community_flags WHERE post_id=? AND reporter_id=?",
                post.id, post.applicant) != 0) throw missing();
        return now;
    }

    private void lockAccounts(UUID first, UUID second) {
        var live = db.queryForList("""
                SELECT id FROM accounts WHERE id IN (?,?) AND deleted_at IS NULL ORDER BY id FOR NO KEY UPDATE
                """, UUID.class, first, second);
        if (live.size() != (first.equals(second) ? 1 : 2)) throw missing();
    }

    private void requireNewConnection(Target post) {
        // A prior revoked membership needs a fresh invitation through the existing team flow.
        boolean existing = post.team != null
                ? count("SELECT count(*) FROM memberships WHERE team_id=? AND account_id=?", post.team, post.applicant) > 0
                : count("""
                        SELECT count(*) FROM friendships WHERE ended_at IS NULL
                        AND ((sender=? AND recipient=?) OR (sender=? AND recipient=?))
                        """, post.owner, post.applicant, post.applicant, post.owner) > 0;
        if (existing) throw new ApiFailure(VERSION_CONFLICT);
    }

    private boolean replayed(UUID actor, UUID key, String body, UUID id) {
        return requests.claimSingle(actor, "community", key, body, id).isPresent();
    }

    private int count(String sql, Object... values) { return db.queryForObject(sql, Integer.class, values); }
    private Timestamp now() { return Timestamp.from(clock.instant().truncatedTo(ChronoUnit.MICROS)); }
    private static Timestamp yesterday(Timestamp now) { return Timestamp.from(now.toInstant().minus(Duration.ofDays(1))); }
    private static ApiFailure missing() { return new ApiFailure(NOT_FOUND); }
}
