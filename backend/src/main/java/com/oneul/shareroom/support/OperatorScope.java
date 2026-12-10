package com.oneul.shareroom.support;

import java.sql.Timestamp;
import java.time.Clock;
import java.util.UUID;
import com.oneul.shareroom.auth.AccountOidcUser;
import org.springframework.beans.factory.annotation.Value;

import com.oneul.shareroom.api.ApiFailure;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;

@Component
public class OperatorScope {
    private final JdbcTemplate jdbc;
    private final Clock clock;

    private final String masterEmail;

    OperatorScope(JdbcTemplate jdbc, Clock clock, @Value("${SHAREROOM_MASTER_EMAIL:}") String masterEmail) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.masterEmail = masterEmail.strip();
    }

    public boolean isMaster(AccountOidcUser user) {
        var token = user.getIdToken();
        return !masterEmail.isEmpty() && token.getIssuer() != null
                && "https://accounts.google.com".equals(token.getIssuer().toExternalForm())
                && Boolean.TRUE.equals(token.getEmailVerified()) && masterEmail.equalsIgnoreCase(token.getEmail());
    }

    public boolean isAiReader(UUID id) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM ai_usage_readers WHERE account_id=?)", Boolean.class, id));
    }

    public boolean canReadAiUsage(AccountOidcUser user) {
        return isMaster(user) || isAiReader(user.getAccountId());
    }

    public boolean hasAccess(UUID actor) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM operator_roles WHERE account_id = ? AND revoked_at IS NULL)
                """, Boolean.class, actor));
    }

    public void requireOperator(UUID actor) {
        if (!hasAccess(actor)) throw new ApiFailure(FORBIDDEN);
    }

    public void requireTeam(UUID actor, UUID team) {
        if (jdbc.queryForList("""
                SELECT team_id FROM operator_roles WHERE account_id = ? AND team_id = ? AND revoked_at IS NULL FOR SHARE
                """, UUID.class, actor, team).isEmpty()) throw new ApiFailure(NOT_FOUND);
    }

    public void audit(UUID team, UUID actor, UUID ticketId, UUID runId, String kind) {
        jdbc.update("""
                INSERT INTO operator_audit_events (team_id, actor_id, ticket_id, run_id, kind, occurred_at)
                VALUES (?, ?, ?, ?, ?, ?)
                """, team, actor, ticketId, runId, kind, Timestamp.from(clock.instant()));
    }
}
