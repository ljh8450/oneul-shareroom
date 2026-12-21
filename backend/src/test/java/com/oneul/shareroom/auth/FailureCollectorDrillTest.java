package com.oneul.shareroom.auth;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.AppenderBase;
import com.oneul.shareroom.ShareroomApplication;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

/** Test-only loopback log relay. The production path only emits the classified log event. */
@Testcontainers
@EnabledIfEnvironmentVariable(named="SHAREROOM_COLLECTOR_DRILL",matches="1")
class FailureCollectorDrillTest {
    @Container static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12").withReuse(false);
    @TempDir Path spool;
    private static final String RECORD = "storage_failure requestId=[0-9a-f-]{36} release=0123456789abcdef "
            + "route=meeting_write error=database";
    private static final String BODY = """
            {"title":"%s","startsAt":null,"callUrl":null,"preparations":[]}
            """;
    private static final String PRIVATE = "private-content-collector-fixture";

    @Test
    void correlateRedactedReceiptsAndResumeASessionAfterReplacingTheServer() throws Exception {
        assertThat(PG.getHost()).isIn("localhost","127.0.0.1");
        var observer = new JdbcTemplate(new DriverManagerDataSource(PG.getJdbcUrl(),PG.getUsername(),PG.getPassword()));
        var ids = new ArrayList<UUID>();
        UUID owner, team = UUID.randomUUID();
        String cookie;
        String path = "/api/teams/" + team + "/meetings";
        try (var relay = new Collector()) {
            try (var first = app(); var api = api(first)) {
                var user = api.login(9911);
                cookie = user.authenticated("/api/me").build().headers().firstValue("Cookie").orElseThrow();
                owner = user.owner;
                observer.update("INSERT INTO teams(id,name) VALUES(?,'시험')",team);
                observer.update("""
                        INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                        VALUES(gen_random_uuid(),?,?,'LEADER',now())
                        """,team,owner);
                observer.execute("ALTER TABLE meetings ADD CONSTRAINT reject_canary CHECK (title <> '" + PRIVATE + "')");
                // Keep the app and session store available while the incident sink alone rejects writes.
                observer.execute("ALTER TABLE meeting_failure_references ADD CONSTRAINT reject_relay CHECK(false)");
                var logger = (Logger) LoggerFactory.getLogger("com.oneul.shareroom.api.ApiControllerAdvice");
                relay.start();
                logger.addAppender(relay);
                try {
                    health(api);
                    for (int i=0;i<10;i++) save(user,path);
                    measure(user,path,"baseline");
                    ids.add(failure(user,path));
                    await(() -> relay.ack.containsKey(ids.getFirst()));
                    long delayed = relay.ack.get(ids.getFirst());
                    assertThat(delayed).isGreaterThanOrEqualTo(120);
                    relay.down = true;
                    for (int i=0;i<6;i++) ids.add(failure(user,path));
                    await(() -> relay.unavailable.get()>0);
                    assertThat(relay.queue).hasSize(4);
                    assertThat(relay.loss.get()).isEqualTo(2);
                    health(api);
                    measure(user,path,"collector_503");
                    relay.down = false;
                    await(() -> relay.ack.size()==5);
                    ids.add(failure(user,path));
                    await(() -> relay.ack.size()==6);
                    assertThat(relay.ack.keySet()).containsExactlyInAnyOrderElementsOf(
                            List.of(ids.get(0),ids.get(1),ids.get(2),ids.get(3),ids.get(4),ids.get(7)));
                    assertThat(relay.received).hasSize(6).allMatch(line -> line.matches(RECORD)
                            && !line.contains(owner.toString()) && !line.contains(PRIVATE) && !line.contains(cookie));
                    assertThat(relay.invalid.get()).isZero();
                    assertThat(ids).doesNotHaveDuplicates();
                    assertThat(observer.queryForObject("SELECT count(*) FROM meeting_failure_references",Integer.class)).isZero();
                    System.out.printf(Locale.ROOT,
                            "COLLECTOR emitted=%d ack=%d overflow=%d retries=%d first_ack_ms=%d oldest_ack_ms=%d%n",
                            ids.size(),relay.ack.size(),relay.loss.get(),relay.unavailable.get(),delayed,
                            relay.ack.values().stream().mapToLong(Long::longValue).max().orElseThrow());
                } finally {
                    logger.detachAppender(relay);
                    relay.stop();
                }
            }
        }

        Path volume = spool.resolve("LOCAL");
        List<Path> receipts;
        try (var files = Files.list(volume)) { receipts = files.toList(); }
        assertThat(receipts).hasSize(ids.size());
        observer.execute("ALTER TABLE meeting_failure_references DROP CONSTRAINT reject_relay");
        try (var replacement = app(); var api = api(replacement)) {
            var user = api.new Session(cookie);
            assertThat(user.owner).isEqualTo(owner);
            health(api);
            long firstSaveMillis = save(user,path)/1_000_000;
            await(() -> receipts.stream().noneMatch(Files::exists));
            // The relay can die after committing and before unlinking. Reattach one such receipt.
            Files.createFile(receipts.getFirst());
            await(() -> Files.notExists(receipts.getFirst()));
            assertThat(observer.queryForList("SELECT request_id FROM meeting_failure_references WHERE owner_id=?",
                    UUID.class,owner)).containsExactlyInAnyOrderElementsOf(ids);
            assertThat(observer.queryForObject("SELECT count(DISTINCT incident_id) FROM meeting_failure_references",
                    Integer.class)).isOne();
            measure(user,path,"replacement");
            assertThat(observer.queryForObject("SELECT count(*) FROM meetings WHERE team_id=?",Integer.class,team))
                    .isEqualTo(911);
            System.out.printf("REPLACEMENT receipts=%d unique_incidents=1 first_201_ms=%d saved=911%n",
                    receipts.size(),firstSaveMillis);
        }
    }

    private ConfigurableApplicationContext app() {
        for (String key : List.of("SPRING_DATASOURCE_URL","SPRING_FLYWAY_URL","SPRING_APPLICATION_JSON",
                "SPRING_CONFIG_IMPORT","SHAREROOM_AI_API_KEY","SHAREROOM_AI_API_KEY_FILE",
                "SHAREROOM_VAPID_PRIVATE_KEY","SHAREROOM_STRIPE_KEY","SHAREROOM_INCIDENT_GITHUB_KEY_FILE",
                "GOOGLE_CLIENT_SECRET","GOOGLE_CLIENT_ID")) {
            if (!System.getenv().getOrDefault(key,"").isBlank())
                throw new IllegalStateException("Remove live settings before running the loopback drill: " + key);
        }
        return new SpringApplicationBuilder(ShareroomApplication.class,OidcSessionIntegrationTest.ProviderConfiguration.class)
                .run("--server.port=0","--server.address=127.0.0.1","--google.client.id=false",
                        "--spring.datasource.url="+PG.getJdbcUrl(),"--spring.datasource.username="+PG.getUsername(),
                        "--spring.datasource.password="+PG.getPassword(),"--spring.datasource.hikari.maximum-pool-size=4",
                        "--spring.flyway.enabled=true","--spring.flyway.url="+PG.getJdbcUrl(),
                        "--spring.flyway.user="+PG.getUsername(),"--spring.flyway.password="+PG.getPassword(),
                        "--shareroom.incident.environment=LOCAL","--shareroom.incident.spool="+spool,
                        "--spring.session.jdbc.cleanup-cron=-","--shareroom.push.worker.enabled=false",
                        "--shareroom.notices.scheduler.enabled=false","--shareroom.ai.worker.enabled=false",
                        "--shareroom.ai.base-url=http://127.0.0.1:1","--RENDER_GIT_COMMIT=0123456789abcdef",
                        "--SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174");
    }

    private FixtureApi api(ConfigurableApplicationContext app) {
        return new FixtureApi(app.getEnvironment().getRequiredProperty("local.server.port",Integer.class),
                app.getBean(ObjectMapper.class),app.getBean(OidcSessionIntegrationTest.MockOidcProvider.class));
    }

    private void health(FixtureApi api) throws Exception {
        var response = api.client.send(api.request("/actuator/health").build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(api.json.readTree(response.body()).path("status").asString()).isEqualTo("UP");
    }

    private UUID failure(FixtureApi.Session user,String path) throws Exception {
        var error = user.exchange("failure","POST",path,null,BODY.formatted(PRIVATE),500);
        assertThat(error.get("code").asString()).isEqualTo("SERVER_ERROR");
        return UUID.fromString(error.path("requestId").asString());
    }

    private long save(FixtureApi.Session user,String path) throws Exception {
        long started = System.nanoTime();
        var created = user.exchange("save","POST",path,null,BODY.formatted("정상 회차"),201);
        long elapsed = System.nanoTime()-started;
        // One open meeting per team. Retire each fixture through its public route, outside the sample.
        String version = "{\"expectedVersion\":" + created.path("version").asInt() + "}";
        user.send("cancel","POST",path+"/"+created.path("id").asString()+"/cancel",null,version,"application/json",200);
        return elapsed;
    }

    private void measure(FixtureApi.Session user,String path,String phase) throws Exception {
        for (int run=1;run<=3;run++) {
            var samples = new ArrayList<Long>();
            for (int i=0;i<100;i++) {
                samples.add(save(user,path));
            }
            samples.sort(Long::compare);
            System.out.printf(Locale.ROOT,"SAVE phase=%s run=%d count=100 p50_ms=%.3f p95_ms=%.3f p99_ms=%.3f%n",
                    phase,run,samples.get(49)/1e6,samples.get(94)/1e6,samples.get(98)/1e6);
            assertThat(samples.get(94)).isLessThanOrEqualTo(TimeUnit.SECONDS.toNanos(1));
        }
    }

    private static void await(BooleanSupplier condition) throws InterruptedException {
        long limit = System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean() && System.nanoTime()<limit) Thread.sleep(20);
        assertThat(condition.getAsBoolean()).isTrue();
    }

    private static class Collector extends AppenderBase<ILoggingEvent> implements AutoCloseable {
        private record Receipt(UUID id,String line,long start) {}
        final ArrayBlockingQueue<Receipt> queue = new ArrayBlockingQueue<>(4);
        final ConcurrentHashMap<UUID,Long> ack = new ConcurrentHashMap<>();
        final Set<String> received = ConcurrentHashMap.newKeySet();
        final AtomicInteger loss = new AtomicInteger(), invalid = new AtomicInteger(), unavailable = new AtomicInteger();
        final HttpServer server;
        final HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
        final java.util.concurrent.ScheduledExecutorService relay = Executors.newSingleThreadScheduledExecutor();
        volatile boolean down;

        Collector() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
            server.createContext("/collect",exchange -> {
                try (exchange) {
                    String line = new String(exchange.getRequestBody().readAllBytes(),UTF_8);
                    boolean reject = down;
                    if (!reject) {
                        if (received.isEmpty()) {
                            try { Thread.sleep(120); }
                            catch (InterruptedException stop) { Thread.currentThread().interrupt(); return; }
                        }
                        received.add(line);
                    }
                    exchange.sendResponseHeaders(reject ? 503 : 204,-1);
                }
            });
            server.start();
            relay.scheduleWithFixedDelay(this::forward,0,40,TimeUnit.MILLISECONDS);
        }

        @Override protected void append(ILoggingEvent event) {
            var line = event.getFormattedMessage();
            if (!line.startsWith("storage_failure ")) return;
            if (!line.matches(RECORD)) { invalid.incrementAndGet(); return; }
            var id = UUID.fromString(line.split(" ")[1].substring("requestId=".length()));
            if (!queue.offer(new Receipt(id,line,System.nanoTime()))) loss.incrementAndGet();
        }

        private void forward() {
            var entry = queue.peek();
            if (entry==null) return;
            try {
                var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/collect"))
                        .timeout(Duration.ofSeconds(2)).POST(HttpRequest.BodyPublishers.ofString(entry.line())).build();
                var response = client.send(request,HttpResponse.BodyHandlers.discarding());
                if (response.statusCode()!=204) { unavailable.incrementAndGet(); return; }
                queue.remove();
                ack.put(entry.id(),(System.nanoTime()-entry.start())/1_000_000);
            } catch (IOException offline) {
                unavailable.incrementAndGet();
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
            }
        }

        @Override public void close() {
            relay.shutdownNow();
            server.stop(0);
            client.close();
        }
    }
}
