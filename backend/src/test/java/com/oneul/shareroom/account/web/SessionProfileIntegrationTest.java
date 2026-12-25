package com.oneul.shareroom.account.web;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.account.application.AccountService;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.dao.DataAccessException;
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
@SpringBootTest(properties = {"SHAREROOM_MASTER_EMAIL=master@example.org", "spring.session.jdbc.cleanup-cron=-",
        "spring.datasource.hikari.maximum-pool-size=4"})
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
    void lateTouchNeverUndoesANewerTouchRotationExpiryOrDeletion() {
        assertThat(sessions.getClass().getSimpleName()).isEqualTo("Requests");
        checkTouches(sessions);
    }

    private <S extends Session> void checkTouches(SessionRepository<S> store) {
        S session = store.createSession();
        session.setMaxInactiveInterval(Duration.ofMinutes(25));
        session.setAttribute("fixture", "initial");
        store.save(session);
        String id = session.getId();
        var first = store.findById(id);
        var second = store.findById(id);
        Instant later = Instant.ofEpochMilli(first.getLastAccessedTime().toEpochMilli()+2000);
        first.setLastAccessedTime(later.minusSeconds(1));
        second.setLastAccessedTime(later);
        store.save(second);
        store.save(first);
        assertThat(store.findById(id).getLastAccessedTime()).isEqualTo(later);
        assertThat(db.queryForObject("SELECT expiry_time FROM spring_session WHERE session_id = ?",
                Long.class, id)).isEqualTo(later.plus(Duration.ofMinutes(25)).toEpochMilli());
        var rotated = store.findById(id);
        var newId = rotated.changeSessionId();
        rotated.setAttribute("fixture", "rotated");
        store.save(rotated);
        first.setLastAccessedTime(later.plusSeconds(2));
        store.save(first);
        assertThat(store.findById(id)).isNull();
        var valid = store.findById(newId);
        assertThat(valid.<String>getAttribute("fixture")).isEqualTo("rotated");
        assertThat(valid.getLastAccessedTime()).isEqualTo(later);
        db.update("UPDATE spring_session SET push_logout_started=true WHERE session_id=?", newId);
        valid.setLastAccessedTime(later.plusSeconds(3));
        store.save(valid);
        assertThat(db.queryForObject("SELECT last_access_time FROM spring_session WHERE session_id=?",
                Long.class, newId)).isEqualTo(later.toEpochMilli());
        // This request started while the session was live but finished after expiry.
        var delayed = store.findById(newId);
        long past = Instant.now().toEpochMilli() - 10000;
        db.update("UPDATE spring_session SET push_logout_started=false, expiry_time=?, last_access_time=? WHERE session_id=?",
                past, past - 2000, newId);
        delayed.setLastAccessedTime(Instant.ofEpochMilli(past - 1000));
        store.save(delayed);
        assertThat(db.queryForObject("SELECT expiry_time FROM spring_session WHERE session_id=?",
                Long.class, newId)).isEqualTo(past);
        db.update("UPDATE spring_session SET expiry_time=0, last_access_time=0 WHERE session_id=?", newId);
        valid.setLastAccessedTime(later.plusSeconds(4));
        store.save(valid);
        assertThat(store.findById(newId)).isNull();
        var fresh = store.createSession();
        store.save(fresh);
        var pending = store.findById(fresh.getId());
        pending.setLastAccessedTime(pending.getLastAccessedTime().plusSeconds(1));
        store.deleteById(fresh.getId());
        store.save(pending);
        assertThat(store.findById(fresh.getId())).isNull();
    }

    @Test
    void groupClosesBeforeReadingAndNeverSharesLaterChecks() throws Exception {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        UUID first = account().getAccountId(), last = account().getAccountId();
        UUID deleted = account().getAccountId(), pending = account().getAccountId();
        db.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", deleted);
        db.update("""
                INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                SELECT id, account_identity_hash(oidc_issuer, oidc_subject), gen_random_uuid(), now()
                FROM accounts WHERE id = ?
                """, pending);
        var users = java.util.List.of(first, deleted, pending, UUID.randomUUID(), last);
        var pool = db.getDataSource().unwrap(HikariDataSource.class);
        long before = profileReads();
        var results = new ArrayList<Future<Boolean>>();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            // Hold all slots until the 33rd caller needs its own connection.
            try (var a = pool.getConnection(); var b = pool.getConnection();
                 var c = pool.getConnection(); var d = pool.getConnection()) {
                for (int i = 0; i < 40; i++) {
                    var id = users.get(i % users.size());
                    results.add(executor.submit(() -> accounts.isActive(id)));
                }
                var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (pool.getHikariPoolMXBean().getThreadsAwaitingConnection() < 2
                        && System.nanoTime() < deadline) Thread.sleep(5);
                assertThat(pool.getHikariPoolMXBean().getThreadsAwaitingConnection()).isGreaterThanOrEqualTo(2);
            }
            for (int i = 0; i < results.size(); i++) {
                assertThat(results.get(i).get(10, TimeUnit.SECONDS)).isEqualTo(i % 5 == 0 || i % 5 == 4);
            }
        }
        assertThat(profileReads() - before).isBetween(2L, 9L);
        business.executeWithoutResult(status -> {
            db.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", first);
            assertThat(accounts.isActive(first)).isFalse();
            status.setRollbackOnly();
        });
        assertThat(accounts.isActive(first)).isTrue();
        db.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", first);
        assertThat(accounts.isActive(first)).isFalse();
        assertThat(accounts.isActive(last)).isTrue();
    }

    @Test
    void failedAttributeWriteCannotCommitPartOfSessionCreationOrRotation() {
        checkAtomicWrites(sessions);
    }

    private <S extends Session> void checkAtomicWrites(SessionRepository<S> repository) {
        String tooLong = "x".repeat(201);
        S broken = repository.createSession();
        broken.setAttribute(tooLong, "rejected");
        // Spring Session 4.1.2 handles attribute integrity errors internally.
        // Verify the actual persisted state, including the parent session row.
        repository.save(broken);
        assertThat(db.queryForObject("SELECT count(*) FROM spring_session WHERE session_id = ?",
                Long.class, broken.getId())).isZero();
        assertThat(repository.findById(broken.getId())).isNull();

        S valid = repository.createSession();
        String originalId = valid.getId();
        valid.setAttribute("payload", "a".repeat(1024));
        valid.setMaxInactiveInterval(Duration.ofMinutes(8));
        repository.save(valid);
        S rotated = repository.findById(originalId);
        String newId = rotated.changeSessionId();
        rotated.setMaxInactiveInterval(Duration.ofMinutes(10));
        rotated.setAttribute("payload", "b".repeat(1024));
        rotated.setAttribute(tooLong, "rejected");
        // The subsequent update of payload observes the aborted PostgreSQL transaction.
        assertThatThrownBy(() -> repository.save(rotated)).isInstanceOf(DataAccessException.class)
                .hasRootCauseInstanceOf(java.sql.SQLException.class);
        assertThat(repository.findById(newId)).isNull();

        S restored = repository.findById(originalId);
        assertThat(restored.getMaxInactiveInterval()).isEqualTo(Duration.ofMinutes(8));
        assertThat(restored.<String>getAttribute("payload")).isEqualTo("a".repeat(1024));
        restored.setAttribute("payload", "c".repeat(1024));
        String replacement = restored.changeSessionId();
        repository.save(restored);
        assertThat(repository.findById(originalId)).isNull();
        assertThat(repository.findById(replacement).<String>getAttribute("payload")).isEqualTo("c".repeat(1024));
        repository.deleteById(replacement);
        assertThat(repository.findById(replacement)).isNull();
    }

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
