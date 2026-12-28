package com.oneul.shareroom.community;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.community.Community.*;

@Component
class CommunityRead {
    private static final int PAGE_SIZE = 12;
    private static final String OPEN = """
            p.closed_at IS NULL AND p.expires_at > :now
            AND (p.team_id IS NULL OR EXISTS (
                SELECT 1 FROM memberships m WHERE m.team_id=p.team_id AND m.account_id=p.owner_id
                  AND m.role='LEADER' AND m.revoked_at IS NULL))
            """;
    private static final String FEED = """
            SELECT p.* FROM community_posts p WHERE
            """ + OPEN + """
            AND p.owner_id <> :actor
            AND NOT EXISTS (SELECT 1 FROM community_blocks b WHERE
                (b.blocker_id=:actor AND b.blocked_id=p.owner_id) OR
                (b.blocker_id=p.owner_id AND b.blocked_id=:actor))
            AND NOT EXISTS (SELECT 1 FROM community_flags f WHERE f.post_id=p.id AND f.reporter_id=:actor)
            AND NOT EXISTS (SELECT 1 FROM community_applications a WHERE a.post_id=p.id AND a.applicant_id=:actor)
            AND (SELECT count(*) FROM community_applications a WHERE a.post_id=p.id
                 AND a.status IN ('PENDING','APPROVED')) < 8
            AND CASE WHEN p.kind='FRIEND' THEN NOT EXISTS (
                SELECT 1 FROM friendships f WHERE f.ended_at IS NULL AND
                ((f.sender=:actor AND f.recipient=p.owner_id) OR (f.sender=p.owner_id AND f.recipient=:actor)))
            ELSE NOT EXISTS (SELECT 1 FROM memberships m WHERE m.team_id=p.team_id AND m.account_id=:actor)
            END
            AND p.kind=coalesce(:kind,p.kind) AND p.topic=coalesce(:topic,p.topic) AND p.slot=coalesce(:slot,p.slot)
            ORDER BY p.created_at DESC,p.id DESC LIMIT :limit OFFSET :offset
            """;
    private static final String ACTIVITY = """
            SELECT p.*, a.id AS application_id, a.intent, a.status, p.owner_id=:actor AS incoming,
              CASE WHEN p.owner_id=:actor THEN applicant.display_name
                   WHEN a.status='APPROVED' THEN author.display_name END AS peer,
              CASE WHEN p.owner_id=:actor OR a.status='APPROVED' THEN t.name END AS team_name
            FROM community_applications a JOIN community_posts p ON p.id=a.post_id
            JOIN accounts applicant ON applicant.id=a.applicant_id AND applicant.deleted_at IS NULL
            JOIN accounts author ON author.id=p.owner_id AND author.deleted_at IS NULL
            LEFT JOIN teams t ON t.id=p.team_id
            WHERE ((p.owner_id=:actor AND a.status IN ('PENDING','APPROVED'))
               OR (a.applicant_id=:actor AND a.status IN ('PENDING','APPROVED','DECLINED','JOINED')))
            AND NOT EXISTS (SELECT 1 FROM community_flags f WHERE f.post_id=p.id AND f.reporter_id=a.applicant_id)
            AND NOT EXISTS (SELECT 1 FROM community_blocks b WHERE
                (b.blocker_id=a.applicant_id AND b.blocked_id=p.owner_id) OR
                (b.blocker_id=p.owner_id AND b.blocked_id=a.applicant_id))
            AND
            """ + OPEN + " ORDER BY a.created_at DESC,a.id DESC";

    private final NamedParameterJdbcTemplate db;
    private final Clock clock;

    CommunityRead(NamedParameterJdbcTemplate db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Board board(UUID actor, Filter filter) {
        var params = new MapSqlParameterSource("actor", actor).addValue("now", Timestamp.from(clock.instant()))
                .addValue("kind", name(filter.kind())).addValue("slot", name(filter.slot()))
                .addValue("topic", name(filter.topic())).addValue("limit", PAGE_SIZE + 1)
                .addValue("offset", PAGE_SIZE * filter.page());
        var posts = db.query(FEED, params, (row, n) -> post(row));
        var mine = db.query("""
                SELECT p.*, t.name AS team_name FROM community_posts p LEFT JOIN teams t ON t.id=p.team_id
                WHERE p.owner_id=:actor AND
                """ + OPEN + " ORDER BY p.created_at DESC", params,
                (row, n) -> new Owned(post(row), row.getString("team_name")));
        List<Application> received = new ArrayList<>(), sent = new ArrayList<>();
        db.query(ACTIVITY, params, row -> {
            var item = new Application(row.getObject("application_id", UUID.class), post(row),
                    row.getString("intent"), row.getString("status"), row.getString("peer"), row.getString("team_name"));
            (row.getBoolean("incoming") ? received : sent).add(item);
        });
        var teams = db.query("""
                SELECT t.id, t.name FROM teams t JOIN memberships m ON t.id=m.team_id
                WHERE m.account_id=:actor AND m.revoked_at IS NULL AND m.role='LEADER' ORDER BY t.name, t.id
                """, params, (row, n) -> new Team(row.getObject(1, UUID.class), row.getString(2)));
        var blocks = db.query("""
                SELECT id, created_at FROM community_blocks WHERE blocker_id=:actor ORDER BY created_at DESC
                """, params, (row, n) -> new Block(row.getObject(1, UUID.class), row.getTimestamp(2).toInstant()));
        return new Board(posts.stream().limit(PAGE_SIZE).toList(), posts.size() > PAGE_SIZE && filter.page() < 100,
                mine, received, sent, teams, blocks);
    }

    private static String name(Enum<?> value) { return value == null ? null : value.name(); }

    private static Post post(ResultSet row) throws SQLException {
        return new Post(row.getObject("id", UUID.class), row.getString("kind"), row.getString("topic"),
                row.getString("slot"), row.getString("rhythm"), row.getString("style"),
                row.getTimestamp("expires_at").toInstant());
    }
}
