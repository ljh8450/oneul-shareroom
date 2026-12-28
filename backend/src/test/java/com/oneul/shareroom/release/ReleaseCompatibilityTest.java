package com.oneul.shareroom.release;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.push.application.InteractionPushWorker;
import com.oneul.shareroom.push.infrastructure.PushMessage;
import com.oneul.shareroom.push.infrastructure.WebPushSender;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.session.jdbc.JdbcIndexedSessionRepository;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.oneul.shareroom.push.infrastructure.WebPushSender.Outcome.ACCEPTED;
import static com.oneul.shareroom.push.infrastructure.WebPushSender.Outcome.CLAIM_LOST;
import static com.oneul.shareroom.push.infrastructure.WebPushSender.Outcome.RETRY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** SQL compatibility contracts from 78254ae / b05c385 and the current worker. No external sends. */
@Testcontainers
class ReleaseCompatibilityTest {
    @Container static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12");
    private static final String ROLE = "release_runtime";
    private static final String PASSWORD = UUID.randomUUID().toString();
    private static String history;
    private static String runtime;
    private final UUID sender = UUID.randomUUID(), recipient = UUID.randomUUID();
    private final UUID author = UUID.randomUUID(), member = UUID.randomUUID(), team = UUID.randomUUID();
    private final UUID instance = UUID.randomUUID();

    @BeforeAll
    static void prepare() throws Exception {
        new JdbcTemplate(owner()).execute("CREATE ROLE " + ROLE + " LOGIN PASSWORD '" + PASSWORD + "' NOSUPERUSER");
        var scripts = Path.of("..","ops","release");
        history = Files.readString(scripts.resolve("check-history.sql"));
        runtime = Files.readString(scripts.resolve("check-runtime.sql"));
    }

    private static DriverManagerDataSource owner() {
        return new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword());
    }

    private JdbcTemplate database(String schema, boolean admin) {
        var source = admin ? owner() : new DriverManagerDataSource(PG.getJdbcUrl(),ROLE,PASSWORD);
        source.setSchema(schema);
        return new JdbcTemplate(source);
    }

    private void migrate(String schema, int version) {
        var flyway = Flyway.configure().dataSource(owner()).schemas(schema).target(Integer.toString(version)).load();
        flyway.migrate();
        flyway.validate();
        var admin = database(schema,true);
        var state = readOnly(admin,history);
        assertThat(state).containsEntry("schema_name",schema).containsEntry("version",version)
                .containsEntry("main_history",true).containsEntry("failed",0L);
        // Grants are fixture setup on a disposable cluster, never part of the release preflight scripts.
        admin.execute("GRANT USAGE ON SCHEMA " + schema + " TO " + ROLE);
        admin.execute("""
                GRANT SELECT,INSERT,UPDATE,DELETE ON spring_session,spring_session_attributes,
                accounts,teams,memberships,friendships,team_cheers,write_requests,push_subscriptions,
                interaction_inbox,interaction_push,api_traffic_totals,service_active_totals,service_retention_totals
                TO release_runtime
                """);
        admin.execute("GRANT SELECT ON current_interactions TO " + ROLE);
        admin.execute("GRANT SELECT ON invitations,friend_chat_messages TO " + ROLE);
        admin.execute("GRANT SELECT ON account_deletion_ledger TO " + ROLE);
        admin.execute("GRANT SELECT,INSERT,UPDATE ON ai_team_roster_epochs TO " + ROLE);
        admin.execute("GRANT SELECT,UPDATE ON ai_jobs TO " + ROLE);
        if (version >= 47) {
            if (version == 47) assertThat(readOnly(database(schema,false),runtime)).containsEntry("reactions_47",false);
            admin.execute("GRANT SELECT,INSERT,DELETE ON team_cheer_reactions TO " + ROLE);
        }
        if (version >= 50) {
            assertThat(readOnly(database(schema,false),runtime))
                    .containsEntry("notifications_48",true).containsEntry("study_50",false);
            admin.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON study_timers,study_intervals,study_shares TO " + ROLE);
        }
        if (version >= 51) {
            assertThat(readOnly(database(schema,false),runtime)).containsEntry("books_51",false);
            admin.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON community_posts,community_applications,community_flags,community_blocks TO " + ROLE);
        }
        if (version >= 52) {
            assertThat(readOnly(database(schema,false),runtime)).containsEntry("goals_52",false);
            admin.execute("GRANT SELECT,INSERT,UPDATE,DELETE ON study_goals TO " + ROLE);
        }
        var checks = readOnly(database(schema,false),runtime);
        assertThat(checks).containsEntry("schema_name",schema).containsEntry("base_46",true)
                .containsEntry("reactions_47",version>=47).containsEntry("notifications_48",version>=48)
                .containsEntry("study_50",version>=50).containsEntry("books_51",version>=51)
                .containsEntry("goals_52",version>=52);
        System.out.printf("RELEASE schema=%s version=%d base=%s reactions=%s notifications=%s study=%s%n",
                schema,version,checks.get("base_46"),checks.get("reactions_47"),checks.get("notifications_48"),
                checks.get("study_50"));
    }

    private TransactionTemplate transaction(JdbcTemplate db) {
        return new TransactionTemplate(new JdbcTransactionManager(db.getDataSource()));
    }

    private Map<String,Object> readOnly(JdbcTemplate db, String sql) {
        var tx = transaction(db);
        tx.setReadOnly(true);
        return tx.execute(status -> {
            assertThat(db.queryForObject("SHOW transaction_read_only",String.class)).isEqualTo("on");
            return db.queryForMap(sql);
        });
    }

    @Test
    void freshInstallRejectsMissingRuntimeGrantsAndDisabledTrigger() {
        migrate("fresh",48);
        var admin = database("fresh",true);
        var app = database("fresh",false);
        admin.execute("REVOKE INSERT ON api_traffic_totals FROM " + ROLE);
        assertThat(readOnly(app,runtime)).containsEntry("base_46",false).containsEntry("notifications_48",false);
        admin.execute("GRANT INSERT ON api_traffic_totals TO " + ROLE);
        admin.execute("REVOKE SELECT ON account_deletion_ledger FROM " + ROLE);
        assertThat(readOnly(app,runtime)).containsEntry("base_46",false);
        admin.execute("GRANT SELECT ON account_deletion_ledger TO " + ROLE);
        admin.execute("REVOKE EXECUTE ON FUNCTION notify_friendship_change() FROM PUBLIC");
        assertThat(readOnly(app,runtime)).containsEntry("notifications_48",false);
        admin.execute("GRANT EXECUTE ON FUNCTION notify_friendship_change() TO " + ROLE);
        admin.execute("ALTER TABLE friendships DISABLE TRIGGER notify_friendship");
        assertThat(readOnly(app,runtime)).containsEntry("notifications_48",false);
        admin.execute("ALTER TABLE friendships ENABLE TRIGGER notify_friendship");
        assertThat(readOnly(app,runtime)).containsEntry("notifications_48",true).containsEntry("study_50",false);
        seed(app);
        String session = signIn(sessions(app));
        exercise(app,session,1,true);
    }

    @Test
    void studyPreflightRejectsLostTimerPrivilegesAndInactiveRevocationTriggers() {
        migrate("study_fresh",52);
        var admin = database("study_fresh",true);
        var app = database("study_fresh",false);
        for (String table : List.of("study_timers","study_intervals","study_shares")) {
            admin.execute("REVOKE DELETE ON " + table + " FROM " + ROLE);
            assertThat(readOnly(app,runtime)).containsEntry("study_50",false).containsEntry("missing",table+".DELETE");
            admin.execute("GRANT DELETE ON " + table + " TO " + ROLE);
        }
        for (String trigger : List.of("friendship_study_revoke","account_study_records","account_private_chats")) {
            String table = trigger.startsWith("account") ? "accounts" : "friendships";
            admin.execute("ALTER TABLE " + table + " DISABLE TRIGGER " + trigger);
            assertThat(readOnly(app,runtime)).containsEntry("study_50",false).containsEntry("missing",trigger);
            admin.execute("ALTER TABLE " + table + " ENABLE TRIGGER " + trigger);
        }
        assertThat(readOnly(app,runtime)).containsEntry("study_50",true).containsEntry("books_51",true).containsEntry("missing","");
        admin.execute("ALTER TABLE memberships DISABLE TRIGGER end_leader_recruitment");
        assertThat(readOnly(app,runtime)).containsEntry("study_50",true).containsEntry("books_51",false)
                .containsEntry("missing","end_leader_recruitment");
    }

    @Test
    void goalPreflightRequiresOwnerErasureAndRuntimePrivileges() {
        migrate("goals_fresh",52);
        var admin = database("goals_fresh",true);
        var app = database("goals_fresh",false);
        admin.execute("REVOKE DELETE ON study_goals FROM " + ROLE);
        assertThat(readOnly(app,runtime)).containsEntry("goals_52",false).containsEntry("missing","study_goals.DELETE");
        admin.execute("GRANT DELETE ON study_goals TO " + ROLE);
        admin.execute("ALTER TABLE accounts DISABLE TRIGGER erase_account_study_goal");
        assertThat(readOnly(app,runtime)).containsEntry("goals_52",false).containsEntry("missing","erase_account_study_goal");
        admin.execute("ALTER TABLE accounts ENABLE TRIGGER erase_account_study_goal");
        assertThat(readOnly(app,runtime)).containsEntry("goals_52",true).containsEntry("missing","");
    }

    @Test
    void oldFriendshipWritesRevokeStudyOnV50WithoutLosingTheSessionOrTimer() {
        migrate("study_upgrade",49);
        var old = database("study_upgrade",false);
        seed(old);
        String session = signIn(sessions(old));
        var request = friendship(old);
        old.update("UPDATE friendships SET accepted_at=now() WHERE id=?",request);
        migrate("study_upgrade",50);
        var app = database("study_upgrade",false);
        assertThat(app.queryForObject("SELECT count(*) FROM study_shares",Integer.class)).isZero();
        app.update("""
                INSERT INTO study_timers(account_id,id,minutes,remaining_ms,deadline)
                VALUES(?,gen_random_uuid(),25,1500000,now()+interval '25 minutes')
                """,sender);
        app.update("""
                INSERT INTO study_intervals(id,account_id,timer_id,started_at,ends_at)
                SELECT gen_random_uuid(),account_id,id,deadline-interval '25 minutes',deadline FROM study_timers
                """);
        app.update("""
                INSERT INTO study_shares(friendship_id,account_id,mode,granted_at)
                VALUES(?,?,'STATUS',now()),(?,?,'BOTH',now())
                """,request,sender,request,recipient);
        assertThat(app.queryForObject("SELECT count(*) FROM study_shares",Integer.class)).isEqualTo(2);
        exercise(old,session,1,true);
        old.update("UPDATE friendships SET ended_at=now() WHERE id=?",request);
        assertThat(app.queryForObject("SELECT count(*) FROM study_shares",Integer.class)).isZero();
        assertThat(app.queryForObject("""
                SELECT count(*) FROM study_timers t JOIN study_intervals i ON i.timer_id=t.id
                WHERE t.account_id=? AND i.ends_at=t.deadline
                """,Integer.class,sender)).isOne();
    }

    @Test
    void existingSessionAndPendingDeliverySurviveUpgradeOverlapAndWorkerRollback() throws Exception {
        migrate("upgraded",46);
        var old = database("upgraded",false);
        seed(old);
        String session = signIn(sessions(old));
        exercise(old,session,1,false);
        var request = friendship(old);
        migrate("upgraded",47);
        var next = database("upgraded",false);
        exercise(next,session,2,true);
        assertThat(old.queryForList("SELECT id FROM current_interactions WHERE friendship_id=?",UUID.class,request)).isEmpty();
        migrate("upgraded",48);
        exercise(next,session,3,true);
        assertThat(next.queryForList("""
                SELECT account_id FROM current_interactions WHERE friendship_id=? AND kind='FRIEND_REQUEST'
                """,UUID.class,request)).containsExactly(recipient);
        assertThat(old.queryForObject("SELECT count(*) FROM interaction_push WHERE event_id=?",Integer.class,request)).isZero();
        overlappingRequest(old,next);
        overlappingWorkers(old,next);

        // Roll back only the SQL client and worker. V48 triggers remain active on old writes.
        exercise(old,session,4,false);
        old.update("UPDATE friendships SET accepted_at=now() WHERE id=?",request);
        assertThat(next.queryForList("""
                SELECT account_id FROM current_interactions WHERE friendship_id=? AND kind='FRIEND_ACCEPTED'
                """,UUID.class,request)).containsExactly(sender);
        assertThat(old.queryForObject("SELECT count(*) FROM interaction_push WHERE event_id=? AND pending",Integer.class,request))
                .isOne();
        old.update("UPDATE friendships SET ended_at=now() WHERE id=?",request);
        assertThat(next.queryForObject("SELECT count(*) FROM interaction_push WHERE event_id=?",Integer.class,request)).isZero();
        var newRequest = friendship(old);
        assertThat(next.queryForList("SELECT account_id FROM current_interactions WHERE friendship_id=?",UUID.class,newRequest))
                .containsExactly(recipient);
        assertThat(next.queryForObject("SELECT count(*) FROM interaction_push WHERE event_id=? AND pending",Integer.class,newRequest))
                .isOne();
        assertThat(next.queryForObject("SELECT count(*) FROM team_cheer_reactions",Integer.class)).isEqualTo(2);
        assertThat(next.queryForObject("SELECT count(*) FROM spring_session",Integer.class)).isOne();
        assertThat(next.queryForObject("SELECT count(*) FROM team_cheers",Integer.class)).isEqualTo(7);
    }

    private void seed(JdbcTemplate db) {
        for (UUID account : List.of(sender,recipient)) {
            db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                    account,account.toString());
            String endpoint = "https://example.invalid/" + account;
            db.update("""
                    INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id)
                    VALUES(gen_random_uuid(),?,?,?,'synthetic','synthetic',gen_random_uuid())
                    """,account,endpoint,ApiRequest.sha256(endpoint));
        }
        db.update("INSERT INTO teams(id,name) VALUES(?,'호환성')",team);
        db.update("""
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                VALUES(?,?,?,'LEADER',now()),(?,?,?,'MEMBER',now())
                """,author,team,sender,member,team,recipient);
    }

    private UUID friendship(JdbcTemplate db) {
        UUID id = UUID.randomUUID();
        db.update("INSERT INTO friendships(id,sender,recipient,created_at) VALUES(?,?,?,now()-interval '1 hour')",
                id,sender,recipient);
        return id;
    }

    private JdbcIndexedSessionRepository sessions(JdbcTemplate db) {
        return new JdbcIndexedSessionRepository(db,transaction(db));
    }

    private <S extends Session> String signIn(SessionRepository<S> sessions) {
        var session = sessions.createSession();
        Instant now = Instant.now();
        var token = new OidcIdToken("fixture",now,now.plusSeconds(3600),Map.of("sub","fixture"));
        var user = new DefaultOidcUser(List.of(new SimpleGrantedAuthority("ROLE_USER")),token);
        session.setAttribute("viewer",new AccountOidcUser(sender,user));
        sessions.save(session);
        return session.getId();
    }

    private void exercise(JdbcTemplate db, String sessionId, int stage, boolean reactions) {
        Session session = sessions(db).findById(sessionId);
        assertThat(session).isNotNull();
        AccountOidcUser actor = session.getAttribute("viewer");
        assertThat(actor.getAccountId()).isEqualTo(sender);
        UUID event = UUID.randomUUID();
        cheer(db,event);
        assertThat(db.queryForList("""
                SELECT i.event_id FROM current_interactions i JOIN interaction_push p
                ON i.id=p.notice_id AND i.event_id=p.event_id WHERE i.account_id=? AND p.pending
                """,UUID.class,recipient)).containsExactly(event);
        if (reactions) {
            db.update("INSERT INTO team_cheer_reactions(cheer_id,recipient,membership_id) VALUES(?,?,?)",event,team,member);
        }
        db.update("""
                INSERT INTO api_traffic_totals VALUES(?,now(),?,0,0,1)
                ON CONFLICT(instance) DO UPDATE SET requests=excluded.requests
                WHERE api_traffic_totals.requests<excluded.requests
                """,instance,stage);
        assertThat(db.queryForObject("SELECT requests FROM api_traffic_totals WHERE instance=?",Integer.class,instance))
                .isEqualTo(stage);
    }

    private void cheer(JdbcTemplate db, UUID event) {
        db.update("""
                INSERT INTO team_cheers(id,sender,author,recipient,target,phrase,sent_at,sent_day)
                VALUES(?,?,?,?,?,'합성',now(),current_date)
                """,event,team,author,team,member);
    }

    private int claimRequest(JdbcTemplate db, UUID key, UUID event) {
        return db.update("""
                INSERT INTO write_requests(actor_id,operation,request_key,request_hash,result_resource_ids)
                VALUES(?,'releaseCheer',?,?,jsonb_build_array(?::text))
                ON CONFLICT(actor_id,operation,request_key) DO NOTHING
                """,sender,key,ApiRequest.sha256("fixture"),event);
    }

    private void overlappingRequest(JdbcTemplate old, JdbcTemplate next) throws Exception {
        UUID key = UUID.randomUUID(), event = UUID.randomUUID();
        try (var task = Executors.newSingleThreadExecutor()) {
            var retry = transaction(old).execute(status -> {
                assertThat(claimRequest(old,key,event)).isOne();
                cheer(old,event);
                var competing = task.submit(() -> claimRequest(next,key,UUID.randomUUID()));
                long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime()<deadline) {
                    if (old.queryForObject("""
                            SELECT EXISTS(SELECT FROM pg_locks WHERE NOT granted AND locktype='transactionid')
                            """,Boolean.class)) return competing;
                    java.util.concurrent.locks.LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                throw new AssertionError("Concurrent request never waited for the first claim");
            });
            assertThat(retry.get(5,TimeUnit.SECONDS)).isZero();
        }
        assertThat(next.queryForObject("""
                SELECT result_resource_ids->>0 FROM write_requests WHERE actor_id=? AND request_key=?
                """,String.class,sender,key)).isEqualTo(event.toString());
    }

    private void overlappingWorkers(JdbcTemplate old, JdbcTemplate next) throws Exception {
        var transport = mock(WebPushSender.class);
        var accepted = new AtomicInteger();
        when(transport.sendNotice(any(),any(),any(),any(),any())).thenAnswer(call -> {
            PushMessage message = call.getArgument(3);
            assertThat(message).isEqualTo(PushMessage.TEAM_CHEER);
            BooleanSupplier authorize = call.getArgument(4);
            if (!authorize.getAsBoolean()) return new WebPushSender.Result(CLAIM_LOST,null,null);
            assertThat(legacyClaim(old)).isEmpty();
            if (accepted.get() == 1) return new WebPushSender.Result(RETRY,"NETWORK_ERROR",null);
            accepted.incrementAndGet();
            return new WebPushSender.Result(ACCEPTED,null,null);
        });
        var worker = new InteractionPushWorker(next,transport);
        UUID prior = legacyClaim(old).getFirst();
        worker.poll();
        assertThat(accepted.get()).isZero();
        // The replacement event takes over the same device row. A late legacy ACK cannot clear it.
        cheer(next,UUID.randomUUID());
        assertThat(old.update("UPDATE interaction_push SET pending=false WHERE event_id=? AND attempts=1",prior)).isZero();
        worker.poll();
        worker.poll();
        assertThat(accepted.get()).isOne();
        cheer(old,UUID.randomUUID());
        worker.poll();
        assertThat(legacyClaim(old)).isEmpty();
        assertThat(old.queryForObject("""
                SELECT count(*) FROM interaction_push WHERE NOT pending AND ready_at='infinity'
                """,Integer.class)).isOne();
    }

    private List<UUID> legacyClaim(JdbcTemplate db) {
        // SQL contract of the two-minute lease used by 78254ae and b05c385.
        return db.queryForList("""
                WITH eligible AS (
                    SELECT p.notice_id,p.subscription_id FROM interaction_push p
                    JOIN current_interactions i ON i.id=p.notice_id AND i.event_id=p.event_id
                    JOIN push_subscriptions s ON s.id=p.subscription_id AND s.account_id=i.account_id
                      AND s.updated_at=p.registered_at AND s.revoked_at IS NULL
                    WHERE i.read_at IS NULL AND i.happened_at>now()-interval '1 day'
                      AND p.pending AND p.ready_at<=now() AND p.attempts<4
                    ORDER BY p.ready_at,p.notice_id,p.subscription_id LIMIT 12 FOR UPDATE OF p SKIP LOCKED)
                UPDATE interaction_push q SET ready_at=now()+interval '2 minutes',attempts=attempts+1
                FROM eligible e WHERE q.notice_id=e.notice_id AND q.subscription_id=e.subscription_id
                RETURNING q.event_id
                """,UUID.class);
    }
}
