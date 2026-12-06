package com.oneul.shareroom.incident;

import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;

@Component
public class IncidentAccess {
    private final JdbcTemplate jdbc;

    IncidentAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean canManage(UUID actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM incident_operators WHERE account_id = ? AND revoked_at IS NULL)
                """, Boolean.class, actor));
    }

    public void requireManager(UUID actor) {
        if (jdbc.queryForList("SELECT account_id FROM incident_operators WHERE account_id = ? AND revoked_at IS NULL FOR SHARE",
                UUID.class, actor).isEmpty()) throw new ApiFailure(FORBIDDEN);
    }
}
