package com.oneul.shareroom.chat;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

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

    // Bind the generation too. Leaving and rejoining cannot revive an old socket. Return only
    // authorized ordinals and a single fresh author name, regardless of the message or room size.
    Grants grants(ChatFile.Room kind, UUID room, List<Viewer> viewers, UUID author) {
        boolean team = kind == ChatFile.Room.TEAM;
        String since = team ? "m.joined_at" : "f.accepted_at";
        String sql = "SELECT coalesce(array_agg(p.ord::integer), '{}'), min(" + since + "), " + """
                 (SELECT display_name FROM accounts WHERE id = ?)
                 FROM unnest(?::uuid[], ?::varchar[], ?::timestamptz[]) WITH ORDINALITY AS p(actor, sid, joined, ord)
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
                """) + " WHERE (p.joined IS NULL OR p.joined = " + since + ")"
                + " AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = p.actor)";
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
}
