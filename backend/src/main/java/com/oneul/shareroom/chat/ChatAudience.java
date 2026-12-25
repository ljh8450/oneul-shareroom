package com.oneul.shareroom.chat;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.notice.application.Notices;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Recheck a whole room with one fixed statement, including sessions revoked since upgrade. */
@Repository
class ChatAudience {
    record Viewer(UUID actor, String session, Instant joined) {}
    record Grants(boolean[] allowed, Instant joined, String author) {}

    private final JdbcTemplate db;

    ChatAudience(JdbcTemplate db) {
        this.db = db;
    }

    private static String since(boolean team) {
        return team ? "m.joined_at" : "f.accepted_at";
    }

    // Bind the generation too. Leaving and rejoining cannot revive an old socket.
    private static String authorized(boolean team) {
        return """
                 JOIN spring_session s ON s.session_id = p.sid AND s.principal_name = p.actor::text
                      AND s.expiry_time > ? AND NOT s.push_logout_started
                 JOIN spring_session_attributes auth ON auth.session_primary_id = s.primary_id
                      AND auth.attribute_name = 'SPRING_SECURITY_CONTEXT'
                 JOIN accounts a ON a.id = p.actor AND a.deleted_at IS NULL
                """ + (team ? """
                 JOIN memberships m ON m.team_id = ? AND m.account_id = p.actor AND m.revoked_at IS NULL
                """ : """
                 JOIN friendships f ON f.id = ? AND p.actor IN (f.sender, f.recipient)
                      AND f.accepted_at IS NOT NULL AND f.ended_at IS NULL
                """) + " WHERE (p.joined IS NULL OR p.joined = " + since(team) + ")"
                + " AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = p.actor)";
    }

    // Session, room and both unread counts share the same statement snapshot.
    java.util.OptionalLong badge(ChatFile.Room kind, UUID room, Viewer viewer) {
        if (viewer.joined() == null) return java.util.OptionalLong.empty();
        String sql = Notices.UNREAD_COUNTS + """
                 FROM (VALUES (?::uuid, ?::varchar, ?::timestamptz)) AS p(actor, sid, joined)
                """ + authorized(kind == ChatFile.Room.TEAM);
        return db.query(sql, (row, i) -> row.getLong(1) + row.getLong(2),
                viewer.actor(), viewer.actor(), viewer.actor(), viewer.session(), Timestamp.from(viewer.joined()),
                System.currentTimeMillis(), room).stream().mapToLong(Long::longValue).findFirst();
    }

    // Return only authorized ordinals and a single fresh author name, regardless of room size.
    Grants grants(ChatFile.Room kind, UUID room, List<Viewer> viewers, UUID author) {
        boolean team = kind == ChatFile.Room.TEAM;
        if (!team && viewers.size() == 2 && viewers.get(0).joined() != null && viewers.get(1).joined() != null)
            return pair(room, viewers.get(0), viewers.get(1), author);
        String sql = "SELECT coalesce(array_agg(p.ord::integer), '{}'), min(" + since(team) + "), " + """
                 (SELECT display_name FROM accounts WHERE id = ?)
                 FROM unnest(?::uuid[], ?::varchar[], ?::timestamptz[]) WITH ORDINALITY AS p(actor, sid, joined, ord)
                """ + authorized(team);
        return db.query(sql, ps -> {
            ps.setObject(1, author);
            ps.setArray(2, ps.getConnection().createArrayOf("uuid", viewers.stream().map(Viewer::actor).toArray()));
            ps.setArray(3, ps.getConnection().createArrayOf("varchar", viewers.stream().map(Viewer::session).toArray()));
            ps.setArray(4, ps.getConnection().createArrayOf("timestamptz", viewers.stream()
                    .map(v -> v.joined() == null ? null : v.joined().toString()).toArray()));
            ps.setLong(5, System.currentTimeMillis());
            ps.setObject(6, room);
        }, (row, i) -> {
            boolean[] allowed = new boolean[viewers.size()];
            for (int ordinal : (Integer[]) row.getArray(1).getArray()) allowed[ordinal - 1] = true;
            var joined = row.getTimestamp(2);
            return new Grants(allowed, joined == null ? null : joined.toInstant(), row.getString(3));
        }).getFirst();
    }

    // Most direct messages go to two connected browsers. Use fixed columns and
    // return a two-bit mask instead of encoding three arrays and an ordinal array.
    // Even two sockets of the same account need separate session checks.
    private Grants pair(UUID room, Viewer first, Viewer second, UUID author) {
        String sql = """
                SELECT coalesce(bit_or(p.flag), 0), min(f.accepted_at),
                       (SELECT display_name FROM accounts WHERE id = ?)
                FROM (VALUES (?::uuid, ?::varchar, ?::timestamptz, 1),
                             (?::uuid, ?::varchar, ?::timestamptz, 2)) AS p(actor, sid, joined, flag)
                """ + authorized(false);
        return db.queryForObject(sql, (row, i) -> {
            int mask = row.getInt(1);
            Timestamp joined = row.getTimestamp(2);
            return new Grants(new boolean[] {(mask & 1) != 0, (mask & 2) != 0},
                    joined == null ? null : joined.toInstant(), row.getString(3));
        }, author, first.actor(), first.session(), Timestamp.from(first.joined()),
                second.actor(), second.session(), Timestamp.from(second.joined()), System.currentTimeMillis(), room);
    }
}
