package com.oneul.shareroom.support;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import com.oneul.shareroom.account.infrastructure.AccountRepository;
import com.oneul.shareroom.ai.AiCallUsage;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/operator")
class ServiceOperationsController {
    private final OperatorScope scope;
    private final AiCallUsage usage;
    private final JdbcTemplate db;
    private final AccountRepository accounts;

    ServiceOperationsController(OperatorScope scope, AiCallUsage usage, JdbcTemplate db, AccountRepository accounts) {
        this.scope = scope;
        this.usage = usage;
        this.db = db;
        this.accounts = accounts;
    }

    @GetMapping("/ai-usage")
    ResponseEntity<AiCallUsage.Report> usage(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) LocalDate date) {
        if (!scope.canReadAiUsage(user)) throw new ApiFailure(FORBIDDEN);
        return privateResult(usage.report(date));
    }

    record Team(UUID id, String name) {}
    record Roles(String displayName, boolean aiUsage, List<Team> teams) {}
    record Change(String role, UUID teamId, Boolean enabled) {}

    @GetMapping("/roles/{target}")
    ResponseEntity<Roles> roles(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID target) {
        if (!scope.isMaster(user)) throw new ApiFailure(FORBIDDEN);
        return privateResult(rolesOf(target));
    }

    @PutMapping("/roles/{target}")
    @Transactional
    ResponseEntity<Roles> set(@AuthenticationPrincipal AccountOidcUser user, @PathVariable UUID target,
            @RequestBody Change change) {
        if (!scope.isMaster(user)) throw new ApiFailure(FORBIDDEN);
        if (change.enabled() == null) throw new ApiFailure(VALIDATION_FAILED);
        if (!accounts.isActive(target)) throw new ApiFailure(NOT_FOUND);
        boolean enable = change.enabled();
        int changed;
        if ("AI_USAGE".equals(change.role()) && change.teamId() == null) {
            changed = enable ? db.update("INSERT INTO ai_usage_readers VALUES (?) ON CONFLICT DO NOTHING", target)
                    : db.update("DELETE FROM ai_usage_readers WHERE account_id=?", target);
        } else if ("TEAM_OPERATOR".equals(change.role()) && change.teamId() != null) {
            if (!Boolean.TRUE.equals(db.queryForObject("SELECT EXISTS(SELECT 1 FROM teams WHERE id=?)",
                    Boolean.class, change.teamId()))) throw new ApiFailure(NOT_FOUND);
            changed = enable ? db.update("""
                    INSERT INTO operator_roles(account_id,team_id) VALUES (?,?)
                    ON CONFLICT(account_id,team_id) DO UPDATE SET revoked_at=NULL,granted_at=now()
                    WHERE operator_roles.revoked_at IS NOT NULL
                    """, target, change.teamId()) : db.update("""
                    UPDATE operator_roles SET revoked_at=now() WHERE account_id=? AND team_id=? AND revoked_at IS NULL
                    """, target, change.teamId());
        } else throw new ApiFailure(VALIDATION_FAILED);
        if (changed > 0) db.update("""
                INSERT INTO service_role_changes(actor_id,target_id,role,team_id,enabled) VALUES (?,?,?,?,?)
                """, user.getAccountId(), target, change.role(), change.teamId(), enable);
        return privateResult(rolesOf(target));
    }

    private Roles rolesOf(UUID id) {
        if (!accounts.isActive(id)) throw new ApiFailure(NOT_FOUND);
        return new Roles(accounts.findById(id).orElseThrow().getDisplayName(), scope.isAiReader(id), db.query("""
                SELECT t.id,t.name FROM teams t JOIN operator_roles r ON t.id=r.team_id
                WHERE r.account_id=? AND r.revoked_at IS NULL ORDER BY t.name,t.id
                """, (r,n) -> new Team(r.getObject(1, UUID.class), r.getString(2)), id));
    }

    private static <T> ResponseEntity<T> privateResult(T body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }
}
