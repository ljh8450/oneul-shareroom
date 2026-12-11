package com.oneul.shareroom.support;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.incident.IncidentAccess;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiRequest.accountId;

@Service
class OperatorOverview {
    private final JdbcTemplate jdbc;
    private final OperatorScope operators;
    private final IncidentAccess incidents;
    private final AiCallUsage aiUsage;
    private final Clock clock;

    OperatorOverview(JdbcTemplate jdbc, OperatorScope operators, IncidentAccess incidents, AiCallUsage aiUsage, Clock clock) {
        this.jdbc = jdbc;
        this.operators = operators;
        this.incidents = incidents;
        this.aiUsage = aiUsage;
        this.clock = clock;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Overview read(AccountOidcUser principal) {
        UUID actor = accountId(principal);
        Instant asOf = clock.instant();
        boolean teamOperator = operators.hasAccess(actor);
        boolean aiReader = operators.canReadAiUsage(principal);
        boolean incidentOperator = incidents.canManage(actor);
        if (!teamOperator && !aiReader && !incidentOperator) throw new ApiFailure(FORBIDDEN);

        Queue unanswered = teamOperator ? queue("""
                SELECT count(*) OVER (), t.id, t.created_at
                FROM support_tickets t
                JOIN operator_roles r ON r.team_id = t.team_id AND r.account_id = ? AND r.revoked_at IS NULL
                WHERE t.status = 'OPEN' AND NOT EXISTS (SELECT 1 FROM support_replies a WHERE a.ticket_id = t.id)
                ORDER BY t.created_at, t.id LIMIT 1
                """, actor) : null;
        Queue failedDeliveries = teamOperator ? queue("""
                SELECT count(*) OVER (), d.id, d.due_at
                FROM support_deliveries d
                JOIN operator_roles r ON r.team_id = d.team_id AND r.account_id = ? AND r.revoked_at IS NULL
                WHERE d.state = 'FAILED'
                ORDER BY d.due_at, d.id LIMIT 1
                """, actor) : null;
        Queue activeIncidents = incidentOperator ? queue("""
                SELECT count(*) OVER (), id, detected_at
                FROM incidents WHERE recovered_at IS NULL
                ORDER BY detected_at, id LIMIT 1
                """) : null;
        return new Overview(actor, asOf, unanswered, failedDeliveries, aiReader ? ai(asOf) : null, activeIncidents);
    }

    private Queue queue(String sql, Object... args) {
        return jdbc.query(sql, (row, index) -> new Queue(row.getLong(1), row.getObject(2, UUID.class),
                row.getTimestamp(3).toInstant()), args).stream().findFirst().orElse(new Queue(0, null, null));
    }

    private Ai ai(Instant asOf) {
        var usage = aiUsage.report(aiUsage.dayOf(asOf));
        return jdbc.queryForObject("""
                SELECT count(*) FILTER (WHERE error_code IS DISTINCT FROM 'DAILY_API_LIMIT'),
                       count(*) FILTER (WHERE error_code = 'DAILY_API_LIMIT')
                FROM ai_jobs WHERE status = 'FAILED'
                """, (row, index) -> new Ai(row.getLong(1), row.getLong(2), usage.day(), usage.total(),
                usage.currentDailyLimit(), "INTERNAL_CALL_LEDGER", "NOT_CONNECTED"));
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Overview(UUID viewerId, Instant asOf, Queue unanswered, Queue failedDeliveries, Ai ai, Queue activeIncidents) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record Queue(long count, UUID oldestId, Instant oldestAt) {}

    record Ai(long failed, long limited, LocalDate day, int calls, int dailyLimit, String usageSource, String costStatus) {}
}
