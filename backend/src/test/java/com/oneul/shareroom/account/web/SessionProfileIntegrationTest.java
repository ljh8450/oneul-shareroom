package com.oneul.shareroom.account.web;

import java.io.IOException;
import java.time.Instant;
import java.util.UUID;

import com.oneul.shareroom.account.application.AccountService;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"SHAREROOM_MASTER_EMAIL=master@example.org", "spring.session.jdbc.cleanup-cron=-"})
class SessionProfileIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    @Autowired SessionController controller;
    @Autowired AccountService accounts;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate business;
    @Autowired SessionRepository<?> sessions;

    @Test
    void sessionSaveAndRevocationRemainIndependentOfBusinessRollback() {
        verifyRollback(sessions);
    }

    private <S extends Session> void verifyRollback(SessionRepository<S> repository) {
        UUID owner = account().getAccountId();
        S session = repository.createSession();
        session.setAttribute("fixture", "current");
        business.executeWithoutResult(status -> {
            assertThat(db.update("UPDATE accounts SET display_name = 'save' WHERE id = ?", owner)).isOne();
            repository.save(session);
            status.setRollbackOnly();
        });
        assertThat(db.queryForObject("SELECT display_name FROM accounts WHERE id = ?", String.class, owner))
                .isEqualTo("테스트");
        String saved = repository.findById(session.getId()).getAttribute("fixture");
        assertThat(saved).isEqualTo("current");
        business.executeWithoutResult(status -> {
            assertThat(db.update("UPDATE accounts SET display_name = 'delete' WHERE id = ?", owner)).isOne();
            repository.deleteById(session.getId());
            status.setRollbackOnly();
        });
        assertThat(db.queryForObject("SELECT display_name FROM accounts WHERE id = ?", String.class, owner))
                .isEqualTo("테스트");
        assertThat(repository.findById(session.getId())).isNull();
    }

    @Test
    void oneProfileReadIncludesCurrentRightsAndMatchesTheUpdateResponse() throws IOException {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        var user = account();
        var id = user.getAccountId();
        var team = UUID.randomUUID();
        db.update("INSERT INTO teams (id, name) VALUES (?, '테스트 팀')", team);
        db.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", id, team);
        db.update("INSERT INTO incident_operators (account_id) VALUES (?)", id);
        db.update("INSERT INTO ai_usage_readers (account_id) VALUES (?)", id);

        // Count only the controller's profile reads. HTTP session and active-account checks are separate.
        long before = profileReads();
        var current = profile(user);
        assertThat(profileReads() - before).isOne();
        assertThat(current.get("guidePending").asBoolean()).isTrue();
        assertFlags(current, true, false, true, true);
        assertFlags(profile(account()), false, false, false, false);

        db.update("INSERT INTO friendships (id, sender, recipient, created_at) VALUES (?, ?, ?, now())",
                UUID.randomUUID(), id, account().getAccountId());
        before = profileReads();
        var entry = friendEntry(user);
        assertThat(profileReads() - before).isOne();
        assertThat(entry.path("items")).hasSize(1);
        assertThat(entry.path("account").path("guidePending").asBoolean()).isTrue();
        assertFlags(entry.path("account"), true, false, true, true);

        controller.claimGuide(user);
        db.update("UPDATE operator_roles SET revoked_at = now() WHERE account_id = ?", id);
        db.update("DELETE FROM ai_usage_readers WHERE account_id = ?", id);
        ResponseEntity<?> saved = controller.updateProfile(user, json.createObjectNode().put("displayName", " 새 이름 "));
        JsonNode updated = json.valueToTree(saved.getBody());
        assertThat(updated.get("displayName").asString()).isEqualTo("새 이름");
        assertThat(updated.get("guidePending").asBoolean()).isFalse();
        assertFlags(updated, false, false, false, true);
        assertFlags(profile(user), false, false, false, true);
        var refreshed = friendEntry(user).path("account");
        assertThat(refreshed.path("guidePending").asBoolean()).isFalse();
        assertThat(refreshed.path("displayName").asString()).isEqualTo("새 이름");
        assertFlags(refreshed, false, false, false, true);
        db.update("UPDATE incident_operators SET revoked_at = now() WHERE account_id = ?", id);
        assertFlags(profile(user), false, false, false, false);
        assertFlags(friendEntry(user).path("account"), false, false, false, false);
    }

    @Test
    void friendEntryCannotReuseTheSnapshotOfAnotherAccount() {
        var previous = account();
        var current = account();
        accounts.updateDisplayName(previous.getAccountId(), "이전 사용자");
        var request = new MockHttpServletRequest("GET", "/api/friends/entry");
        request.setAttribute(AccountService.FriendEntry.class.getName(),
                accounts.friendEntry(previous.getAccountId()).orElseThrow());
        ResponseEntity<?> response = controller.friendEntry(current, request);
        JsonNode result = json.valueToTree(response.getBody());
        assertThat(result.path("viewer").asString()).isEqualTo(current.getAccountId().toString());
        assertThat(result.path("account").path("displayName").asString()).isEqualTo("테스트");
    }

    @Test
    void neverReuseAnEarlierViewersProfileWhenReadingMe() throws Exception {
        var previous = account();
        var current = account();
        accounts.updateDisplayName(previous.getAccountId(), "이전 사용자");
        var request = new MockHttpServletRequest("GET", "/api/me");
        request.setAttribute(AccountService.VerifiedProfile.class.getName(),
                new AccountService.VerifiedProfile(previous.getAccountId(),
                        accounts.profile(previous.getAccountId()).orElseThrow()));
        JsonNode result = json.valueToTree(controller.me(current, request, new MockHttpServletResponse()).getBody());
        assertThat(result.path("id").asString()).isEqualTo(current.getAccountId().toString());
        assertThat(result.path("displayName").asString()).isEqualTo("테스트");
    }

    @Test
    void masterAndAiAccessStillRequireVerifiedGoogleIdentityWithoutADatabaseGrant() throws IOException {
        UUID id = account().getAccountId();
        var verified = principal(id, "master@example.org", true);
        var unverified = principal(id, "master@example.org", false);
        assertFlags(profile(verified), false, true, true, false);
        assertFlags(profile(unverified), false, false, false, false);
        assertFlags(friendEntry(verified).path("account"), false, true, true, false);
        assertFlags(friendEntry(unverified).path("account"), false, false, false, false);
    }

    @Test
    void deletionAndLedgerReplayBothPreventProfileReadsAndWrites() throws IOException {
        var deleted = account();
        var pending = account();
        db.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", deleted.getAccountId());
        db.update("""
                INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                SELECT id, account_identity_hash(oidc_issuer, oidc_subject), gen_random_uuid(), now()
                FROM accounts WHERE id = ?
                """, pending.getAccountId());
        for (var user : java.util.List.of(deleted, pending)) {
            assertThat(accounts.isActive(user.getAccountId())).isFalse();
            var response = new MockHttpServletResponse();
            controller.me(user, new MockHttpServletRequest(), response);
            assertThat(response.getStatus()).isEqualTo(401);
            assertThatThrownBy(() -> controller.friendEntry(user, new MockHttpServletRequest())).isInstanceOf(ApiFailure.class);
            assertThatThrownBy(() -> controller.updateProfile(user, json.createObjectNode().put("displayName", "변경")))
                    .isInstanceOf(ApiFailure.class);
            assertThat(db.queryForObject("SELECT display_name FROM accounts WHERE id = ?", String.class,
                    user.getAccountId())).isEqualTo("테스트");
        }
    }

    private long profileReads() {
        return db.queryForObject("""
                SELECT coalesce(sum(calls), 0) FROM pg_stat_statements
                WHERE (query ILIKE 'SELECT%' OR query ILIKE 'WITH%') AND query NOT ILIKE '%pg_stat_statements%'
                  AND query ILIKE ANY (ARRAY['%from accounts %', '%from friendships %', '%operator_roles%',
                                             '%incident_operators%', '%ai_usage_readers%'])
                """, Long.class);
    }

    private JsonNode friendEntry(AccountOidcUser user) {
        ResponseEntity<?> response = controller.friendEntry(user, new MockHttpServletRequest());
        assertThat(response.getHeaders().getCacheControl()).contains("private", "no-store");
        return json.valueToTree(response.getBody());
    }

    private JsonNode profile(AccountOidcUser user) throws IOException {
        ResponseEntity<?> response = controller.me(user, new MockHttpServletRequest(), new MockHttpServletResponse());
        assertThat(response.getHeaders().getCacheControl()).contains("private", "no-store");
        return json.valueToTree(response.getBody());
    }

    private static void assertFlags(JsonNode profile, boolean operator, boolean master, boolean aiUsage, boolean incident) {
        assertThat(profile.get("operator").asBoolean()).isEqualTo(operator);
        assertThat(profile.get("master").asBoolean()).isEqualTo(master);
        assertThat(profile.get("aiUsage").asBoolean()).isEqualTo(aiUsage);
        assertThat(profile.get("incidentOperator").asBoolean()).isEqualTo(incident);
    }

    private AccountOidcUser account() {
        UUID id = UUID.randomUUID();
        db.update("""
                INSERT INTO accounts (id, oidc_issuer, oidc_subject, display_name, guide_pending)
                VALUES (?, 'https://accounts.google.com', ?, '테스트', true)
                """, id, id.toString());
        return principal(id, "member@example.org", true);
    }

    private static AccountOidcUser principal(UUID id, String email, boolean verified) {
        var now = Instant.now();
        var token = OidcIdToken.withTokenValue("fixture").issuedAt(now).expiresAt(now.plusSeconds(60))
                .issuer("https://accounts.google.com").subject(id.toString())
                .claim("email", email).claim("email_verified", verified).build();
        return new AccountOidcUser(id, new DefaultOidcUser(null, token));
    }
}
