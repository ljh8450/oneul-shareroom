package com.oneul.shareroom.account.infrastructure;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.account.application.AccountService.FriendEntry;
import com.oneul.shareroom.account.application.AccountService.Profile;
import com.oneul.shareroom.chat.ChatService;
import com.oneul.shareroom.chat.FriendListQuery;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class SessionProfiles {
    // Read the session's UI flags together. Protected operations still check their own current scope.
    private static final String PROFILE = """
            SELECT a.display_name, a.guide_pending,
                   EXISTS (SELECT 1 FROM operator_roles o
                           WHERE o.account_id = a.id AND o.revoked_at IS NULL) AS is_operator,
                   EXISTS (SELECT 1 FROM ai_usage_readers r WHERE r.account_id = a.id) AS ai_reader,
                   EXISTS (SELECT 1 FROM incident_operators i
                           WHERE i.account_id = a.id AND i.revoked_at IS NULL) AS incident_operator
            FROM accounts a
            WHERE a.id = ? AND a.deleted_at IS NULL
              AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id)
            """;

    // Materialize the viewer once, even for a long list. A missing viewer must never return friends.
    private static final String ENTRY = "WITH profile AS MATERIALIZED (" + PROFILE + ") "
            + "SELECT profile.*, friends.* FROM profile LEFT JOIN (" + FriendListQuery.SELECT
            + ") friends ON true" + FriendListQuery.ORDER;

    private final JdbcTemplate db;

    SessionProfiles(JdbcTemplate db) {
        this.db = db;
    }

    public Optional<Profile> profile(UUID actor) {
        return db.query(PROFILE, (rs, i) -> readProfile(rs), actor).stream().findFirst();
    }

    public boolean active(UUID actor) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM accounts a WHERE a.id = ? AND a.deleted_at IS NULL
                    AND NOT EXISTS (SELECT 1 FROM account_deletion_ledger d WHERE d.account_id = a.id))
                """, Boolean.class, actor));
    }

    public Optional<FriendEntry> friendEntry(UUID actor) {
        return db.query(ENTRY, rs -> {
            if (!rs.next()) return Optional.empty();
            var profile = readProfile(rs);
            var friends = new ArrayList<ChatService.Friend>();
            do {
                if (rs.getObject("friendship_id") != null) friends.add(FriendListQuery.read(rs));
            } while (rs.next());
            return Optional.of(new FriendEntry(actor, profile, friends));
        }, actor, actor);
    }

    private static Profile readProfile(ResultSet rs) throws SQLException {
        return new Profile(rs.getString("display_name"), rs.getBoolean("guide_pending"),
                rs.getBoolean("is_operator"), rs.getBoolean("ai_reader"), rs.getBoolean("incident_operator"));
    }
}
