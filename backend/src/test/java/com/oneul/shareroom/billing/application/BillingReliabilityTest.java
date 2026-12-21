package com.oneul.shareroom.billing.application;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.billing.infrastructure.BillingRepository;
import com.oneul.shareroom.billing.infrastructure.StripeBilling;
import com.oneul.shareroom.billing.infrastructure.StripeBilling.Redirect;
import com.oneul.shareroom.billing.infrastructure.StripeBilling.Session;
import com.oneul.shareroom.entitlement.application.TeamEntitlements;
import com.oneul.shareroom.entitlement.infrastructure.EntitlementRepository;
import com.oneul.shareroom.push.application.MeetingReminders;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.team.infrastructure.TeamRepository;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.oneul.shareroom.billing.infrastructure.StripeBilling.PLAN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** Real transaction proxies, repository and isolated PostgreSQL. The provider is entirely in memory. */
@Testcontainers
@SpringJUnitConfig
class BillingReliabilityTest {
    private static final int AMOUNT = 14900;
    private static final long PERIOD = 2_592_000;
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    static class Pool extends HikariDataSource {
        final ThreadLocal<Long> acquisition = new ThreadLocal<>();
        @Override public Connection getConnection() throws SQLException {
            long start = System.nanoTime();
            var connection = super.getConnection();
            acquisition.set(System.nanoTime() - start);
            return connection;
        }
    }

    @Configuration
    @EnableTransactionManagement
    @Import({TeamBilling.class, BillingRepository.class, TeamService.class, TeamRepository.class,
            TeamEntitlements.class, EntitlementRepository.class})
    static class Config {
        @Bean Pool pool() {
            var pool = new Pool();
            pool.setJdbcUrl(POSTGRES.getJdbcUrl());
            pool.setUsername(POSTGRES.getUsername());
            pool.setPassword(POSTGRES.getPassword());
            pool.setMaximumPoolSize(4);
            Flyway.configure().dataSource(pool).load().migrate();
            return pool;
        }
        @Bean JdbcTemplate jdbc(Pool pool) { return new JdbcTemplate(pool); }
        @Bean JdbcTransactionManager tx(Pool pool) { return new JdbcTransactionManager(pool); }
        @Bean Clock clock() { return Clock.systemUTC(); }
        @Bean ObjectMapper json() { return new ObjectMapper(); }
    }

    @MockitoBean StripeBilling provider;
    @MockitoBean WriteRequests writes;
    @MockitoBean MeetingReminders reminders;
    @Autowired JdbcTemplate db;
    @Autowired Pool pool;
    @Autowired JdbcTransactionManager transactionManager;
    @Autowired TeamService teams;
    @Autowired TeamRepository repository;
    @Autowired TeamBilling billing;
    @Autowired BillingRepository ledger;
    @Autowired TeamEntitlements access;
    @Autowired ObjectMapper json;
    private final UUID actor = UUID.randomUUID();

    @BeforeEach
    void prepare() {
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                actor, actor.toString());
        when(provider.enabled()).thenReturn(true);
        when(provider.testMode()).thenReturn(true);
        when(provider.mode()).thenReturn("test");
        when(provider.amount()).thenReturn(AMOUNT);
        when(provider.price()).thenReturn("price_fixture");
        when(provider.checkout(any(), any())).thenAnswer(call -> session(call.getArgument(1)));
    }

    private UUID team() {
        UUID team = UUID.randomUUID();
        repository.createWithLeader(team,"테스트 팀",actor);
        return team;
    }

    private Session session(UUID order) {
        var expiry = Instant.ofEpochSecond(Instant.now().getEpochSecond() + 1800);
        return new Session("cs_test_" + order, new Redirect("https://example.invalid/" + order, expiry));
    }

    @Test
    void lostConfirmationIsReconciledWithTheSameOrderAndAReadBeforeRetry() {
        var team = team();
        var key = UUID.randomUUID();
        var sessions = new java.util.HashMap<UUID, Session>();
        var drop = new AtomicBoolean(true);
        doAnswer(call -> {
            var accepted = sessions.computeIfAbsent(call.getArgument(1), this::session);
            if (drop.getAndSet(false)) throw new ApiFailure(ApiFailure.Reason.BILLING_UNAVAILABLE);
            return accepted;
        }).when(provider).checkout(any(), any());
        assertThatThrownBy(() -> billing.checkout(team,actor,key,PLAN)).isInstanceOf(ApiFailure.class);
        assertThat(billing.view(team,actor).status()).isEqualTo("NONE");
        var reconciled = billing.checkout(team,actor,key,PLAN);
        assertThat(reconciled.created()).isTrue();
        assertThat(billing.view(team,actor).status()).isEqualTo("PENDING");
        var again = billing.checkout(team,actor,key,PLAN);
        assertThat(again.created()).isFalse();
        assertThat(again.redirect()).isEqualTo(reconciled.redirect());
        assertThat(ledger.forRequest(team,key)).hasSize(1);
        assertThat(sessions).containsOnlyKeys(ledger.latest(team).id());
        assertThat(changes(ledger.latest(team).id())).isZero();
    }

    @Test
    void delayedRenewalAndDuplicateDuringTeamWritesCannotReopenACanceledOrder() throws Exception {
        UUID team = team(), other = team();
        billing.checkout(team,actor,UUID.randomUUID(),PLAN);
        UUID order = ledger.latest(team).id();
        long now = Instant.now().getEpochSecond();
        billing.receive(event(team,order,now-30,now+PERIOD));
        assertThat(changes(order)).isOne();
        var deleted = event(team,order,now-10,0);
        var renewal = event(team,order,now-20,now+2*PERIOD);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(provider.portal(any(), any())).thenAnswer(call -> {
            entered.countDown();
            assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();
            return new Redirect("https://example.invalid/portal",null);
        });
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var portal = executor.submit(() -> billing.portal(team,actor));
            try {
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
                var cancel = executor.submit(() -> billing.receive(deleted));
                var sameSave = executor.submit(() -> teams.changeName(team,actor,"같은 팀"));
                var otherSave = executor.submit(() -> teams.changeName(other,actor,"다른 팀"));
                assertThat(otherSave.get(5,TimeUnit.SECONDS).name()).isEqualTo("다른 팀");
                awaitTwoBlockedWriters();
                assertThat(sameSave.isDone()).isFalse();
                assertThat(cancel.isDone()).isFalse();
                release.countDown();
                cancel.get(5,TimeUnit.SECONDS);
                assertThat(sameSave.get(5,TimeUnit.SECONDS).name()).isEqualTo("같은 팀");
                // Hold a second save open until both late deliveries are waiting on it.
                var retries = new TransactionTemplate(transactionManager).execute(status -> {
                    teams.changeName(team,actor,"취소 후 수정");
                    var late = executor.submit(() -> billing.receive(renewal));
                    var repeat = executor.submit(() -> billing.receive(renewal));
                    awaitTwoBlockedWriters();
                    return List.of(late,repeat);
                });
                for (var retry : retries) retry.get(5,TimeUnit.SECONDS);
            } finally {
                release.countDown();
                portal.get(5,TimeUnit.SECONDS);
            }
        }
        // A later invoice created after cancellation cannot extend the paid window.
        billing.receive(event(team,order,now-5,now+3*PERIOD));
        var current = billing.view(team,actor);
        assertThat(current.status()).isEqualTo("CANCELED");
        assertThat(current.history()).hasSize(4);
        assertThat(current.paidUntil()).isEqualTo(Instant.ofEpochSecond(now+2*PERIOD));
        assertThat(access.current(team).validUntil()).isEqualTo(current.paidUntil());
        assertThat(changes(order)).isEqualTo(2);
        billing.checkout(team,actor,UUID.randomUUID(),PLAN);
        UUID replacement = ledger.latest(team).id();
        assertThat(replacement).isNotEqualTo(order);
        billing.receive(event(team,order,now-15,now+4*PERIOD));
        assertThat(billing.view(team,actor).status()).isEqualTo("PENDING");
        assertThat(changes(order)).isEqualTo(2);
        assertThat(changes(replacement)).isZero();
    }

    private void awaitTwoBlockedWriters() {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        int blocked;
        do {
            // Refresh pg_stat_activity even when polling from inside the team write transaction.
            db.execute("SELECT pg_stat_clear_snapshot()");
            blocked = db.queryForObject("""
                    SELECT count(*) FROM pg_stat_activity WHERE datname=current_database()
                        AND cardinality(pg_blocking_pids(pid))>0
                    """,Integer.class);
            if (blocked >= 2) break;
            java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
        } while (System.nanoTime() < deadline);
        assertThat(blocked).isGreaterThanOrEqualTo(2);
    }

    private int changes(UUID order) {
        return db.queryForObject("""
                SELECT count(*) FROM team_entitlement_changes c JOIN billing_events e
                ON e.event_id=c.billing_event_id WHERE e.order_id=?
                """,Integer.class,order);
    }

    private ObjectNode event(UUID team, UUID order, long created, long end) {
        boolean invoice = end > 0;
        var event = json.createObjectNode().put("id","evt_" + UUID.randomUUID()).put("created",created)
                .put("type",invoice ? "invoice.paid" : "customer.subscription.deleted")
                .put("api_version",StripeBilling.VERSION).put("livemode",false);
        var object = event.putObject("data").putObject("object").put("customer","cus_" + order);
        (invoice ? object.putObject("subscription_details") : object).putObject("metadata")
                .put("team",team.toString()).put("order",order.toString()).put("plan",PLAN);
        var line = object.putObject(invoice ? "lines" : "items").putArray("data").addObject().put("quantity",1);
        line.putObject("price").put("id","price_fixture").put("currency","krw").put("unit_amount",AMOUNT)
                .putObject("recurring").put("interval","month").put("interval_count",1);
        if (invoice) {
            object.put("id","in_" + end).put("status","paid").put("subscription","sub_" + order)
                    .put("amount_paid",AMOUNT).put("amount_due",AMOUNT).put("amount_remaining",0).put("currency","krw");
            line.put("type","subscription").put("amount",AMOUNT).put("subscription","sub_" + order)
                    .putObject("period").put("start",end-PERIOD).put("end",end);
        } else object.put("id","sub_" + order).put("status","canceled");
        return event;
    }

    private record Save(long duration, long acquisition) {}

    private Save save(UUID team, String name) {
        long started = System.nanoTime();
        var result = teams.changeName(team,actor,name);
        long duration = System.nanoTime() - started;
        assertThat(result.name()).isEqualTo(name);
        return new Save(duration,pool.acquisition.get());
    }

    @Test
    @EnabledIfEnvironmentVariable(named="SHAREROOM_BILLING_COMPARISON",matches="1")
    void compareSameAndOtherTeamSavesDuringCheckoutAndPortal() throws Exception {
        for (boolean portal : List.of(false,true)) {
            for (int delay : List.of(2,120)) compare(portal,delay);
        }
    }

    private void compare(boolean portal, int delay) throws Exception {
        var same = new ArrayList<Save>();
        var different = new ArrayList<Save>();
        var locked = new ArrayList<Long>();
        var elapsed = new AtomicLong();
        var other = team();
        try (var executor = Executors.newFixedThreadPool(3)) {
            for (int i=-1; i<20; i++) {
                var current = team();
                var key = UUID.randomUUID();
                var entered = new CountDownLatch(1);
                if (portal) {
                    doAnswer(call -> session(call.getArgument(1))).when(provider).checkout(any(),any());
                    billing.checkout(current,actor,key,PLAN);
                    long now = Instant.now().getEpochSecond();
                    billing.receive(event(current,ledger.latest(current).id(),now,now+PERIOD));
                }
                var pause = (org.mockito.stubbing.Answer<Object>) call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
                    long started = System.nanoTime();
                    entered.countDown();
                    Thread.sleep(delay);
                    elapsed.set(System.nanoTime() - started);
                    return portal ? new Redirect("https://example.invalid/portal",null) : session(call.getArgument(1));
                };
                if (portal) doAnswer(pause).when(provider).portal(any(),any());
                else doAnswer(pause).when(provider).checkout(any(),any());
                var request = executor.submit(() -> {
                    if (portal) billing.portal(current,actor);
                    else billing.checkout(current,actor,key,PLAN);
                });
                assertThat(entered.await(5,TimeUnit.SECONDS)).isTrue();
                String name = "수정 " + i;
                var a = executor.submit(() -> save(current,name));
                var b = executor.submit(() -> save(other,name));
                request.get(5,TimeUnit.SECONDS);
                var first = a.get(5,TimeUnit.SECONDS);
                var second = b.get(5,TimeUnit.SECONDS);
                assertThat(changes(ledger.latest(current).id())).isEqualTo(portal ? 1 : 0);
                if (i>=0) {
                    same.add(first);
                    different.add(second);
                    locked.add(elapsed.get());
                }
            }
        }
        System.out.printf(Locale.ROOT,
                "BILLING method=%s delay_ms=%d samples=%d lock_lower_p95_ms=%.3f same_save_p95_ms=%.3f "
                + "other_save_p95_ms=%.3f same_pool_p95_ms=%.6f other_pool_p95_ms=%.6f%n",
                portal ? "portal" : "checkout",delay,same.size(),p95(locked),
                p95(same.stream().map(Save::duration).toList()),p95(different.stream().map(Save::duration).toList()),
                p95(same.stream().map(Save::acquisition).toList()),p95(different.stream().map(Save::acquisition).toList()));
    }

    private static double p95(List<Long> samples) {
        return samples.stream().sorted().skip((long)Math.ceil(samples.size()*.95)-1).findFirst().orElseThrow()/1e6;
    }
}
