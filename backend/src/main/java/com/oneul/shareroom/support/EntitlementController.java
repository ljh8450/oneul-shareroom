package com.oneul.shareroom.support;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.entitlement.TeamEntitlements;
import com.oneul.shareroom.entitlement.UsageMetrics;
import com.oneul.shareroom.team.application.TeamService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.ENTITLEMENT_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.optionalUuid;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class EntitlementController {
    private final TeamEntitlements entitlements;
    private final UsageMetrics metrics;
    private final OperatorScope operators;
    private final TeamService teams;
    private final JdbcTemplate jdbc;

    EntitlementController(TeamEntitlements entitlements, UsageMetrics metrics, OperatorScope operators,
            TeamService teams, JdbcTemplate jdbc) {
        this.entitlements = entitlements;
        this.metrics = metrics;
        this.operators = operators;
        this.teams = teams;
        this.jdbc = jdbc;
    }

    @GetMapping("/teams/{teamId}/entitlement")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<TeamEntitlements.View> current(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId) {
        UUID id = parseUuid(teamId);
        teams.requireMember(id, accountId(user));
        return ok(entitlements.current(id));
    }

    @GetMapping("/operator/entitlements")
    public ResponseEntity<OperatorTeams> list(@AuthenticationPrincipal AccountOidcUser user) {
        UUID actor = accountId(user);
        operators.requireOperator(actor);
        return ok(new OperatorTeams(jdbc.query("""
                SELECT t.id, t.name FROM operator_roles r JOIN teams t ON t.id = r.team_id
                WHERE r.account_id = ? AND r.revoked_at IS NULL ORDER BY t.name, t.id
                """, (row, index) -> new TeamOption(row.getObject("id", UUID.class), row.getString("name")), actor)));
    }

    @GetMapping("/operator/teams/{teamId}/entitlement")
    @Transactional
    public ResponseEntity<OperatorView> configured(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId) {
        UUID id = operatorTeam(user, teamId);
        return ok(new OperatorView(entitlements.configured(id), entitlements.current(id)));
    }

    @PutMapping("/operator/teams/{teamId}/entitlement")
    @Transactional
    public ResponseEntity<TeamEntitlements.View> apply(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @RequestBody JsonNode body) {
        UUID id = operatorTeam(user, teamId);
        return ok(entitlements.apply(id, accountId(user), TeamEntitlements.parse(body)));
    }

    @GetMapping("/teams/{teamId}/audit")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<OpsPage.Page<TeamEntitlements.Change>> history(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "30") String limit) {
        UUID id = auditTeam(user, teamId);
        OpsPage page = OpsPage.parse(cursor, limit);
        return ok(page.page(entitlements.history(id, page.before(), page.beforeId(), page.limit() + 1),
                TeamEntitlements.Change::occurredAt, TeamEntitlements.Change::id));
    }

    @GetMapping("/teams/{teamId}/audit/{eventId}")
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public ResponseEntity<TeamEntitlements.Change> audit(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String eventId) {
        return ok(entitlements.auditItem(auditTeam(user, teamId), parseUuid(eventId)));
    }

    @PostMapping("/usage/events")
    public ResponseEntity<Void> record(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        metrics.record(accountId(user), UsageMetrics.parse(body));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    @GetMapping("/operator/usage")
    @Transactional
    public ResponseEntity<UsageMetrics.Report> report(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String teamId, @RequestParam(required = false) String from,
            @RequestParam(required = false) String to) {
        UUID actor = accountId(user);
        operators.requireOperator(actor);
        UUID scope = optionalUuid(teamId);
        if (scope != null) operators.requireTeam(actor, scope);
        LocalDate end = date(to, metrics.today());
        LocalDate start = date(from, end.minusDays(13));
        if (end.isBefore(start) || end.isAfter(start.plusDays(19))) throw new ApiFailure(VALIDATION_FAILED);
        return ok(metrics.report(actor, scope, start, end));
    }

    private static LocalDate date(String value, LocalDate fallback) {
        if (value == null) return fallback;
        try {
            if (!value.matches("\\d{4}-\\d{2}-\\d{2}") || value.startsWith("0000")) throw new ApiFailure(VALIDATION_FAILED);
            return LocalDate.parse(value);
        } catch (DateTimeParseException malformed) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private UUID operatorTeam(AccountOidcUser user, String teamId) {
        UUID actor = accountId(user);
        UUID id = parseUuid(teamId);
        operators.requireOperator(actor);
        operators.requireTeam(actor, id);
        return id;
    }

    private UUID auditTeam(AccountOidcUser user, String teamId) {
        UUID id = parseUuid(teamId);
        if (!teams.isLeader(id, accountId(user))) throw new ApiFailure(FORBIDDEN);
        if (!entitlements.current(id).auditHistoryEnabled()) throw new ApiFailure(ENTITLEMENT_REQUIRED);
        return id;
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }

    public record TeamOption(UUID teamId, String name) {}
    public record OperatorTeams(List<TeamOption> items) {}
    public record OperatorView(TeamEntitlements.Settings configured, TeamEntitlements.View effective) {}
}
