package com.oneul.shareroom.meeting.infrastructure;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Target;
import com.oneul.shareroom.meeting.domain.FileTrash;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

@Testcontainers
class RevokedFileCleanupTest {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");
    private static final Instant NOW = Instant.parse("2026-12-26T06:00:00Z");
    private static final Instant DUE = NOW.minus(Duration.ofDays(30));
    private static JdbcTemplate db;
    private static RevokedFileCleanup cleanup;
    private static FileTrashRepository trash;
    private static TransactionTemplate tx;
    private final UUID owner = UUID.randomUUID(), member = UUID.randomUUID(), team = UUID.randomUUID();
    private final UUID origin = UUID.randomUUID(), other = UUID.randomUUID();

    @BeforeAll
    static void start() {
        var source = new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        Flyway.configure().dataSource(source).load().migrate();
        db = new JdbcTemplate(source);
        cleanup = new RevokedFileCleanup(db, Clock.fixed(NOW, ZoneOffset.UTC));
        trash = new FileTrashRepository(db, Clock.fixed(NOW, ZoneOffset.UTC));
        tx = new TransactionTemplate(new JdbcTransactionManager(source));
    }

    @BeforeEach
    void seed() {
        db.execute("TRUNCATE accounts, teams CASCADE");
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES (?,'test','user','owner')", owner);
        db.update("INSERT INTO teams(id,name) VALUES (?,'test')", team);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES (?,?,?,'LEADER',now())",
                member, team, owner);
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES (?,?,'original','CANCELED'),(?,?,'other','UNSCHEDULED')",
                origin, team, other, team);
    }

    @Test
    void fileTrashDeadlineIsExclusiveEvenWhenAnotherMeetingProtectsTheFile() {
        var expired = file(null, null, DUE);
        link(expired, other);
        var canceled = file(null, origin, DUE.plusSeconds(5));
        var recent = DUE.plusNanos(1_000);
        var allowed = file(null, null, recent);
        var active = file(null, null, recent);
        file(active, null, null);
        var inconsistent = file(null, null, recent);
        file(inconsistent, other, recent);
        var target = new Target(team, null, null, null);
        assertThat(trash.list(owner, team, true, target, null, 20, NOW))
                .containsExactly(new FileTrash.Item(allowed, "a.txt", 1, recent, NOW.plusNanos(1_000)));
        assertThatThrownBy(() -> restore(expired, DUE)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> restore(canceled, DUE.plusSeconds(5))).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> restore(active, recent)).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> restore(inconsistent, recent)).isInstanceOf(ApiFailure.class);
        restore(allowed, recent);
        assertThat(cleanup.purgeExpired()).isZero();
        assertThat(ids()).contains(expired, allowed);
        assertThat(activeVersions(expired)).isZero();
        assertThat(activeVersions(allowed)).isOne();
    }

    @Test
    void fileTrashRestoreHoldsTheFamilyAcrossCleanupAndNeverRecreatesDeletedRows() {
        var recent = DUE.plusSeconds(1);
        var root = file(null, other, recent);
        var latest = file(root, other, recent);
        var nextCleanup = new RevokedFileCleanup(db, Clock.fixed(NOW.plusSeconds(1), ZoneOffset.UTC));
        tx.executeWithoutResult(status -> {
            trash.restore(owner, team, true, root, recent);
            // The worker sees the old, now expired snapshot on a different connection.
            assertThat(CompletableFuture.supplyAsync(nextCleanup::purgeExpired)
                    .orTimeout(5, TimeUnit.SECONDS).join()).isZero();
        });
        assertThat(nextCleanup.purgeExpired()).isZero();
        assertThat(activeVersions(root)).isEqualTo(2);
        assertThat(linkCount()).isOne();
        var removed = file(null, null, DUE);
        assertThat(cleanup.purgeExpired()).isOne();
        assertThatThrownBy(() -> restore(removed, DUE)).isInstanceOf(ApiFailure.class);
        assertThat(ids()).containsExactlyInAnyOrder(root, latest);
    }

    @Test
    void fileTrashPartialWriteRollsBackAndCanBeRetried() {
        var recent = DUE.plusSeconds(1);
        var root = file(null, other, recent);
        file(root, other, recent);
        db.execute("""
                CREATE FUNCTION skip_revision() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN IF OLD.version = 2 THEN RETURN NULL; END IF; RETURN NEW; END $$;
                CREATE TRIGGER skip_update BEFORE UPDATE ON file_assets FOR EACH ROW EXECUTE FUNCTION skip_revision()
                """);
        try {
            assertThatThrownBy(() -> restore(root, recent)).isInstanceOf(ApiFailure.class);
            assertThat(activeVersions(root)).isZero();
            assertThat(linkCount()).isOne();
        } finally {
            db.execute("DROP TRIGGER skip_update ON file_assets; DROP FUNCTION skip_revision()");
        }
        restore(root, recent);
        assertThat(activeVersions(root)).isEqualTo(2);
    }

    private void restore(UUID root, Instant revoked) {
        tx.executeWithoutResult(status -> trash.restore(owner, team, true, root, revoked));
    }

    private int activeVersions(UUID root) {
        return db.queryForObject("SELECT count(*) FROM file_assets WHERE root_id = ? AND revoked_at IS NULL",
                Integer.class, root);
    }

    @Test
    void requiresThirtyFullDaysForEveryVersionEvenIfTheRootExpired() {
        var expired = file(null, null, DUE);
        var recent = file(null, null, DUE.plusSeconds(1));
        var mixed = file(null, null, DUE.minusSeconds(1));
        var live = file(mixed, null, null);
        var partial = file(null, null, DUE);
        var newer = file(partial, null, DUE.plusSeconds(1));
        assertThat(cleanup.purgeExpired()).isOne();
        assertThat(ids()).doesNotContain(expired).containsExactlyInAnyOrder(recent, mixed, live, partial, newer);
        assertThat(cleanup.purgeExpired()).isZero();
    }

    @Test
    void neverPurgesInconsistentMeetingOrigins() {
        var first = file(null, origin, DUE);
        var second = file(first, other, DUE);
        assertThat(cleanup.purgeExpired()).isZero();
        assertThat(ids()).containsExactlyInAnyOrder(first, second);
        assertThat(linkCount()).isOne();
    }

    @Test
    void protectsDocumentSourcesAndFirstUseOfStandaloneTeamFilesUntilUnlinked() {
        var standalone = file(null, null, DUE);
        link(standalone, other);
        var first = file(null, origin, DUE);
        var latest = file(first, origin, DUE);
        var draft = UUID.randomUUID();
        db.update("""
                INSERT INTO meeting_document_drafts(id,team_id,meeting_id,author_membership_id,kind,meeting_purpose)
                VALUES (?,?,?,?,'AGENDA','STUDY')
                """, draft, team, origin, member);
        db.update("""
                INSERT INTO meeting_document_versions(team_id,draft_id,version,title,content)
                VALUES (?,?,1,'first','{}'),(?,?,2,'latest','{}')
                """, team, draft, team, draft);
        db.update("INSERT INTO meeting_document_sources(team_id,draft_id,draft_version,position,file_id) VALUES (?,?,1,0,?)",
                team, draft, first);
        assertThat(cleanup.purgeExpired()).isZero();
        assertThat(ids()).containsExactlyInAnyOrder(standalone, first, latest);
        db.update("DELETE FROM meeting_document_sources WHERE draft_id = ?", draft);
        assertThat(cleanup.purgeExpired()).isEqualTo(2);
        assertThat(ids()).containsExactly(standalone);
        db.update("DELETE FROM meeting_file_versions WHERE meeting_id = ?", other);
        assertThat(cleanup.purgeExpired()).isOne();
    }

    @Test
    void skipsEntireFamilyWhenRevisionLockedAndRetriesAfterRelease() throws Exception {
        var first = file(null, origin, DUE);
        var second = file(first, origin, DUE);
        try (var connection = db.getDataSource().getConnection();
             var lock = connection.prepareStatement("SELECT id FROM file_assets WHERE id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, second);
            try (var rows = lock.executeQuery()) {
                assertThat(rows.next()).isTrue();
                assertThat(cleanup.purgeExpired()).isZero();
                assertThat(ids()).containsExactlyInAnyOrder(first, second);
                assertThat(linkCount()).isOne();
            } finally {
                connection.rollback();
            }
        }
        assertThat(cleanup.purgeExpired()).isEqualTo(2);
        assertThat(linkCount()).isZero();
    }

    @Test
    void rollsBackOriginalLinkAndAllVersionsOnError() {
        var first = file(null, origin, DUE);
        var second = file(first, origin, DUE);
        db.execute("""
                CREATE FUNCTION reject_purge() RETURNS trigger LANGUAGE plpgsql AS $$
                BEGIN RAISE EXCEPTION 'test failure'; END $$;
                CREATE TRIGGER test_failure AFTER DELETE ON file_assets FOR EACH ROW EXECUTE FUNCTION reject_purge()
                """);
        try {
            assertThatThrownBy(cleanup::purgeExpired).isInstanceOf(DataAccessException.class)
                    .hasStackTraceContaining("test failure");
            assertThat(linkCount()).isOne();
            assertThat(ids()).containsExactlyInAnyOrder(first, second);
        } finally {
            db.execute("DROP TRIGGER test_failure ON file_assets; DROP FUNCTION reject_purge()");
        }
        assertThat(cleanup.purgeExpired()).isEqualTo(2);
        assertThat(linkCount()).isZero();
    }

    @Test
    void protectedFilesDoNotUseUpTheBatch() {
        for (int i = 0; i < RevokedFileCleanup.BATCH_SIZE; i++) {
            link(file(null, null, DUE.minusSeconds(10)), other);
            file(null, null, DUE.minusSeconds(1));
        }
        var last = file(null, null, DUE);
        assertThat(cleanup.purgeExpired()).isEqualTo(RevokedFileCleanup.BATCH_SIZE);
        assertThat(ids()).contains(last);
        assertThat(cleanup.purgeExpired()).isOne();
        assertThat(cleanup.purgeExpired()).isZero();
        assertThat(ids()).hasSize(RevokedFileCleanup.BATCH_SIZE).doesNotContain(last);
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableScheduling
    static class Scheduling {}

    @Test
    void schedulerRunsWithoutUserTrafficAndCanBeDisabled() {
        file(null, null, DUE);
        try (var disabled = context(Map.of("shareroom.files.cleanup.enabled", "false"))) {
            assertThat(disabled.getBeansOfType(RevokedFileCleanupWorker.class)).isEmpty();
        }
        try (var enabled = context(Map.of("shareroom.files.cleanup.initial-delay", "PT0.1S"))) {
            assertThat(enabled.getBeansOfType(RevokedFileCleanupWorker.class)).hasSize(1);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(ids()).isEmpty());
        }
    }

    private AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        var context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("cleanup-test", properties));
        context.registerBean(RevokedFileCleanup.class, () -> cleanup);
        context.register(Scheduling.class, RevokedFileCleanupWorker.class);
        context.refresh();
        return context;
    }

    private UUID file(UUID root, UUID meeting, Instant revoked) {
        var id = UUID.randomUUID();
        db.update("""
                INSERT INTO file_assets(id,root_id,source_file_id,version,owner_id,team_id,meeting_id,kind,
                    name,content_type,content,size,created_at,revoked_at)
                VALUES (?,?,?,?,?,?,?,'ATTACHMENT','a.txt','text/plain',?,1,?,?)
                """, id, root == null ? id : root, root, root == null ? 1 : 2, owner, team, meeting,
                new byte[]{65}, Timestamp.from(DUE.minusSeconds(60)), revoked == null ? null : Timestamp.from(revoked));
        if (meeting != null && root == null) link(id, meeting);
        return id;
    }

    private void link(UUID file, UUID meeting) {
        db.update("INSERT INTO meeting_file_versions(team_id,meeting_id,file_id) VALUES (?,?,?)", team, meeting, file);
    }

    private java.util.List<UUID> ids() {
        return db.queryForList("SELECT id FROM file_assets", UUID.class);
    }

    private int linkCount() {
        return db.queryForObject("SELECT count(*) FROM meeting_file_versions", Integer.class);
    }
}
