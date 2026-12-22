package com.oneul.shareroom.auth;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1", "google.client.id=false", "spring.session.jdbc.cleanup-cron=-",
        "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false",
        "SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174", "SHAREROOM_AI_DAILY_CALL_LIMIT=20000",
        "shareroom.ai.base-url=http://127.0.0.1:1", "shareroom.ai.api-key-file=", "shareroom.ai.api-key=",
        "spring.datasource.hikari.maximum-pool-size=4", "spring.flyway.enabled=true"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class ServiceReliabilityTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer DB = database();

    private static PostgreSQLContainer database() {
        var postgres = new PostgreSQLContainer("postgres:17.12").withDatabaseName("oneul_synthetic").withReuse(false);
        if ("streams".equals(System.getenv("SHAREROOM_RELIABILITY")))
            postgres.withCommand("postgres","-c","shared_preload_libraries=pg_stat_statements");
        return postgres;
    }
    static final int SEED = 20261221;
    @LocalServerPort int port;
    @Autowired OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @Autowired TransactionTemplate tx;

    @DynamicPropertySource
    static void requireIsolation(DynamicPropertyRegistry properties) {
        // Guard before creating the application context and before any Flyway work.
        for (String key : List.of("SPRING_DATASOURCE_URL","SPRING_FLYWAY_URL","SPRING_APPLICATION_JSON",
                "SPRING_DATASOURCE_PASSWORD","SPRING_FLYWAY_PASSWORD","SPRING_CONFIG_IMPORT",
                "SHAREROOM_AI_BASE_URL","SHAREROOM_AI_API_KEY","SHAREROOM_AI_API_KEY_FILE",
                "SHAREROOM_VAPID_PRIVATE_KEY","SHAREROOM_STRIPE_KEY","SHAREROOM_STRIPE_WEBHOOK_SECRET",
                "SHAREROOM_MEDIA_TURN_SECRET","SHAREROOM_METRICS_TOKEN","SHAREROOM_INCIDENT_GITHUB_KEY_FILE",
                "GOOGLE_CLIENT_SECRET","GOOGLE_CLIENT_ID","SHAREROOM_PUBLIC_ORIGIN")) {
            if (!System.getenv().getOrDefault(key,"").isBlank())
                throw new IllegalStateException("Remove live configuration before running the synthetic test: "+key);
        }
        assertThat(DB.getHost()).isIn("localhost","127.0.0.1");
        properties.add("spring.datasource.url",DB::getJdbcUrl);
        properties.add("spring.flyway.url", DB::getJdbcUrl);
        properties.add("spring.flyway.user", DB::getUsername);
        properties.add("spring.flyway.password", DB::getPassword);
    }

    @Test
    void verifySyntheticWorkload() throws Exception {
        String mode = System.getenv().getOrDefault("SHAREROOM_RELIABILITY", "small");
        var observation = BurstObservation.from(System.getenv());
        assertThat(DB.getHost()).isIn("localhost","127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()",String.class)).isEqualTo("oneul_synthetic");
        try (var connection = db.getDataSource().getConnection()) {
            assertThat(connection.getMetaData().getURL()).isEqualTo(DB.getJdbcUrl());
        }
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(number("SELECT count(*) FROM accounts")).isZero();
        assertThat(number("SELECT count(*) FROM flyway_schema_history WHERE success AND version='48'")).isOne();
        var anchor = Instant.now().truncatedTo(ChronoUnit.SECONDS);
        assertThat(mode).isIn("small","daily","aged","sanity","steady","soak","burst","recovery","shape","streams","focused",
                "restore-daily","restore-aged");
        int blocks = mode.equals("small") ? 0 : mode.endsWith("aged") ? 10 : 1;
        int days = blocks == 0 ? 7 : blocks == 10 ? 365 : 90;
        String first = tx.execute(status -> {
            status.setRollbackOnly();
            return seed(anchor,0,7);
        });
        assertThat(number("SELECT count(*) FROM accounts")).isZero();
        String digest = tx.execute(status -> seed(anchor,blocks,days));
        if (blocks == 0) assertThat(digest).isEqualTo(first);
        db.execute("ANALYZE");
        System.out.printf("COHORT seed=%d mode=%s days=%d fingerprint=%s smallRollback=%s%n", SEED,mode,days,digest,first);
        try (var api = new FixtureApi(port,json,provider)) {
            if (blocks==0) verifySmall(api);
            if (mode.startsWith("restore-")) IsolatedRecovery.run(DB,db,api,blocks);
            if (mode.equals("shape")) ReliabilityInbox.compare(db,api);
            if (mode.equals("daily")||mode.equals("aged")) RetentionComparison.run(db,tx,api,days);
            if (List.of("sanity","steady","burst","soak","recovery","streams","focused").contains(mode))
                new ReliabilityLoad(mode,db,api,observation).run();
            if (blocks>0) {
                System.out.println("STORAGE " + json.writeValueAsString(db.queryForList("""
                        SELECT relname, n_live_tup, pg_table_size(relid) AS table_bytes,
                               pg_indexes_size(relid) AS indexes FROM pg_stat_user_tables
                        WHERE relname IN ('personal_tasks','write_requests','interaction_inbox',
                            'team_chat_messages','file_assets','ai_jobs') ORDER BY relname
                        """)));
            }
        }
    }

    String seed(Instant anchor, int blocks, int days) {
        assertThat(number("SELECT count(*) FROM accounts")).isZero();
        script("cohort");
        db.update("INSERT INTO synthetic.run VALUES(?,?,?, ?,?)",SEED,provider.origin(),Timestamp.from(anchor),blocks,days);
        script(blocks == 0 ? "small" : "blocks");
        script("base");
        var actual = db.queryForList("""
                SELECT unnest(ARRAY[(SELECT count(*) FROM accounts),(SELECT count(*) FROM teams),
                    (SELECT count(*) FROM memberships WHERE revoked_at IS NULL),
                    (SELECT count(*) FROM meetings),(SELECT count(*) FROM personal_tasks),
                    (SELECT count(*) FROM push_subscriptions),(SELECT count(*) FROM team_chat_messages),
                    (SELECT count(*) FROM personal_events),(SELECT count(*) FROM routine_templates),
                    (SELECT count(*) FROM friendships),(SELECT count(*) FROM file_assets)])
                """, Integer.class);
        var expected = blocks==0 ? List.of(12,2,7,6,163,7,0,0,0,0,0)
                : List.of(1000,150,600,1500,165800,700,30000,4000,1000,200,100).stream().map(n -> n*blocks).toList();
        assertThat(actual).isEqualTo(expected);
        assertThat(number("SELECT count(DISTINCT team_id) FROM memberships WHERE role='LEADER' AND revoked_at IS NULL"))
                .isEqualTo(expected.get(1));
        assertThat(number("SELECT count(*) FROM meetings WHERE status='UNSCHEDULED'")).isEqualTo(expected.get(1));
        assertThat(number("SELECT count(*) FROM invitations WHERE accepted_at IS NULL AND revoked_at IS NULL"))
                .isEqualTo(expected.get(1));
        assertThat(number("""
                SELECT count(*) FROM teams t
                WHERE (SELECT count(*) FROM memberships m WHERE m.team_id=t.id
                    AND m.role='LEADER' AND m.revoked_at IS NULL)<>1
                    OR (SELECT count(*) FROM invitations i WHERE i.team_id=t.id
                    AND i.revoked_at IS NULL AND i.accepted_at IS NULL)<>1
                    OR (SELECT count(*) FROM meetings m WHERE m.team_id=t.id AND m.status='UNSCHEDULED')<>1
                """)).isZero();
        if (blocks>0) verifyDistribution(blocks);
        assertThat(number("""
                SELECT count(*) FROM accounts a JOIN memberships m ON a.id=m.account_id
                WHERE a.deleted_at IS NOT NULL AND m.revoked_at IS NULL
                """)).isZero();
        return db.queryForObject("""
                SELECT md5(
                (SELECT string_agg(id||':'||account_id||':'||team_id||':'||role,',' ORDER BY id) FROM memberships)
                ||(SELECT string_agg(id||':'||status,',' ORDER BY id) FROM meetings)
                ||(SELECT string_agg(account_id||':'||id,',' ORDER BY id) FROM push_subscriptions)
                ||(SELECT string_agg(owner_id||':'||n,',' ORDER BY owner_id)
                    FROM (SELECT owner_id,count(*) n FROM personal_tasks GROUP BY owner_id) c)
                ||(SELECT string_agg(id::text,',' ORDER BY id)
                    FROM (SELECT id FROM personal_tasks ORDER BY id LIMIT 200) s))
                """,String.class);
    }

    void verifyDistribution(int blocks) {
        var groups=db.queryForList("""
                SELECT unnest(ARRAY[count(*) FILTER(WHERE teams IS NULL), count(*) FILTER(WHERE teams=1),
                       count(*) FILTER(WHERE teams=2), count(*) FILTER(WHERE devices=0),
                       count(*) FILTER(WHERE devices=1), count(*) FILTER(WHERE devices=2),
                       count(*) FILTER(WHERE tasks=0), count(*) FILTER(WHERE tasks=20),
                       count(*) FILTER(WHERE tasks=500), count(*) FILTER(WHERE tasks=10000)])
                FROM synthetic.person p LEFT JOIN
                (SELECT n,count(*) teams FROM synthetic.member GROUP BY n) m USING (n)
                """,Integer.class);
        assertThat(groups).isEqualTo(List.of(500,400,100,400,500,100,100,790,100,10).stream().map(n -> n*blocks).toList());
        assertThat(number("SELECT count(*) FROM interaction_inbox WHERE kind='TEAM' AND read_at IS NULL"))
                .isEqualTo(450*blocks);
    }

    void verifySmall(FixtureApi api) throws Exception {
        var a = api.login(1);
        var room = "/api/teams/" + key("team",1);
        assertThat(a.owner).isEqualTo(key("user",1));
        for (int i=1; i<=10; i++)
            a.exchange("chat","POST",room+"/chat",key("chat",i),"{\"body\":\"sample "+i+"\"}",204);
        assertThat(number("SELECT count(*) FROM team_chat_messages")).isEqualTo(10);
        UUID latest = db.queryForObject("SELECT id FROM team_chat_messages ORDER BY sequence DESC LIMIT 1",UUID.class);
        var counts = db.queryForList("""
                SELECT a.oidc_subject||':'||count(s.id)
                FROM current_interactions i JOIN accounts a ON i.account_id=a.id
                LEFT JOIN interaction_push p ON p.notice_id=i.id AND p.event_id=i.event_id AND p.pending
                LEFT JOIN push_subscriptions s ON s.id=p.subscription_id AND s.account_id=i.account_id
                WHERE i.event_id=? AND i.read_at IS NULL GROUP BY a.oidc_subject ORDER BY 1
                """,String.class,latest);
        assertThat(counts).containsExactly("load-2:0","load-3:1","load-4:2");
        assertThat(number("SELECT count(*) FROM interaction_push")).isEqualTo(3);
        assertThat(number("SELECT count(*) FROM interaction_inbox")).isEqualTo(3);
        for (int denied : List.of(7,8)) api.login(denied).exchange("teamAccess","GET",room,null,null,404);
        var d = api.login(4);
        var inbox = d.get("interactions","/api/interactions").get("items").get(0);
        assertThat(inbox.get("eventId").asString()).isEqualTo(latest.toString());
        UUID notice = UUID.fromString(inbox.get("id").asString());
        UUID previous = db.queryForObject("SELECT id FROM team_chat_messages ORDER BY sequence DESC OFFSET 1 LIMIT 1",UUID.class);
        String read = "/api/interactions/"+notice+"/read/";
        d.exchange("staleRead","POST",read+previous,null,null,404);
        assertThat(d.get("unread","/api/interactions").get("items").get(0).get("unread").asBoolean()).isTrue();
        String pending = "SELECT count(*) FROM interaction_push WHERE notice_id=? AND pending";
        assertThat(db.queryForObject(pending,Integer.class,notice)).isEqualTo(2);
        d.exchange("currentRead","POST",read+latest,null,null,204);
        assertThat(d.get("seen","/api/interactions").get("items").get(0).get("unread").asBoolean()).isFalse();
        assertThat(db.queryForObject(pending,Integer.class,notice)).isZero();
        assertThat(number("SELECT count(*) FROM interaction_push WHERE pending")).isOne();
        var today = d.get("today","/api/today?pagedUnplanned=true");
        assertThat(today.get("unplannedTasks").size()).isEqualTo(20);
        var next = d.get("page","/api/today/unplanned?cursor="+today.get("unplannedNextCursor").asString());
        assertThat(next.get("items").size()).isEqualTo(1);
        assertThat(d.get("full","/api/today").get("unplannedTasks").size()).isEqualTo(21);
        String task = "{\"title\":\"retry\",\"memo\":null,\"plannedDate\":null,\"dueAt\":null}";
        var saved = d.exchange("save","POST","/api/planner/tasks",key("retry",1),task,201);
        assertThat(d.exchange("retry","POST","/api/planner/tasks",key("retry",1),task,200)).isEqualTo(saved);
        // Two distinct cookie jars replay a committed result simultaneously.
        try (var workers=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var barrier=new java.util.concurrent.CyclicBarrier(2);
            var sessions=List.of(d,api.login(4));
            var retries=sessions.stream().map(session -> workers.submit(() -> {
                barrier.await(5,java.util.concurrent.TimeUnit.SECONDS);
                return session.exchange("concurrentRetry","POST","/api/planner/tasks",key("retry",1),task,200);
            })).toList();
            for (var replay:retries) assertThat(replay.get()).isEqualTo(saved);
        }
        assertThat(number("SELECT count(*) FROM personal_tasks")).isEqualTo(164);
        System.out.println("SMALL accounts=12 tasks=163 chat=10 recipients=3 queued=0/1/2 lateRead=404 pendingD=2->0 pendingC=1 paging=20+1 concurrentReplays=2 replayCreates=0");
    }

    private void script(String name) {
        try {
            db.execute(new ClassPathResource("reliability/"+name+".sql").getContentAsString(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    private int number(String sql) { return db.queryForObject(sql,Integer.class); }

    static UUID key(String prefix, int n) {
        try {
            var digest = java.security.MessageDigest.getInstance("MD5").digest(
                    (SEED + ":" + prefix + ":" + n).getBytes(StandardCharsets.UTF_8));
            var bytes = java.nio.ByteBuffer.wrap(digest);
            return new UUID(bytes.getLong(),bytes.getLong());
        } catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
