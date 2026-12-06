package com.oneul.shareroom.incident;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.oneul.shareroom.incident.IncidentData.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false", "shareroom.notices.scheduler.enabled=false", "spring.session.jdbc.cleanup-cron=-"})
class IncidentRelayIntegrationTest {
    private static final Instant NOW = Instant.parse("2030-07-01T12:00:00Z");
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired private JdbcTemplate jdbc;
    @Autowired private IncidentStore store;
    @Autowired private ObjectMapper json;
    @MockitoBean private Clock clock;
    @TempDir private Path folder;
    private final AtomicReference<Instant> time = new AtomicReference<>(NOW);

    @BeforeEach
    void prepare() {
        when(clock.instant()).thenAnswer(call -> time.get());
        jdbc.update("DELETE FROM incident_actions");
        jdbc.update("DELETE FROM incident_monitor_events");
        jdbc.update("DELETE FROM incidents");
        jdbc.update("DELETE FROM incident_relay_gate");
    }

    @Test
    void serializesReportsAndKeepsRecoverySeparateFromAnExistingIssue() throws Exception {
        var episodes = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
        try (var workers = Executors.newFixedThreadPool(4)) {
            var results = episodes.stream().map(episode -> workers.submit(() -> detect(episode))).toList();
            for (var result : results) result.get(10, TimeUnit.SECONDS);
        }
        UUID incident = onlyIncident();
        try (var provider = new MockGitHub(Reply.SUCCESS); var client = HttpClient.newHttpClient();
             var workers = Executors.newFixedThreadPool(2)) {
            var worker = provider.delivery(client);
            var first = workers.submit(worker::processNext);
            var second = workers.submit(worker::processNext);
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            assertThat(provider.creates.get()).isEqualTo(1);
            assertThat(store.get(incident).githubNumber()).isEqualTo(77);
        }
        recover(episodes.getFirst());
        assertThat(store.get(incident).recoveredAt()).isNull();
        episodes.subList(1, 4).forEach(this::recover);
        assertThat(store.get(incident).recoveredAt()).isNotNull();
        assertThat(store.get(incident).githubUrl()).isEqualTo("https://github.com/ops-fixture/incidents/issues/77");
        detect(episodes.getFirst());
        assertThat(onlyIncident()).isEqualTo(incident);
        detect(UUID.randomUUID());
        assertThat(jdbc.queryForList("SELECT id FROM incidents WHERE recovered_at IS NULL", UUID.class)).singleElement()
                .satisfies(id -> assertThat(id).isNotEqualTo(incident));
    }

    @Test
    void respectsProviderLimitsAndReconcilesAStoredIssueAfterTheResponseIsLost() throws Exception {
        detect(UUID.randomUUID());
        UUID incident = onlyIncident();
        try (var provider = new MockGitHub(Reply.RATE_LIMIT); var client = HttpClient.newHttpClient()) {
            var delivery = provider.delivery(client);
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).errorCode()).isEqualTo("GITHUB_RATE_LIMIT");
            time.set(NOW.plusSeconds(119));
            assertThat(delivery.processNext()).isFalse();
            time.set(NOW.plusSeconds(120));
            provider.next.set(Reply.DENIED);
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).state()).isEqualTo(State.BLOCKED);
            assertThat(store.get(incident).errorCode()).isEqualTo("GITHUB_HTTP_403");

            store.recheckOrRetry(incident, null);
            provider.next.set(Reply.LOST_WITH_RECEIPT);
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).state()).isEqualTo(State.CHECK);
            time.set(time.get().plusSeconds(15));
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).state()).isEqualTo(State.LINKED);
            assertThat(provider.creates.get()).isEqualTo(3);
            assertThat(provider.lookups.get()).isEqualTo(1);
            assertThat(provider.issue.get().path("body").asString()).contains("## 배경", "## 완료 기준", incident.toString())
                    .doesNotContain("token-fixture", "support_tickets", "account_id", "ops-fixture/incidents");
            assertThat(store.history(incident)).extracting(Action::action)
                    .contains("MONITOR_DETECTED", "BLOCKED", "RETRY_REQUESTED", "CHECK", "RECONCILIATION_STARTED", "LINKED");
        }
    }

    @Test
    void keepsAnUncertainCreateReadOnlyAndRecoversAnAbandonedLeaseWithoutPosting() throws Exception {
        detect(UUID.randomUUID());
        UUID incident = onlyIncident();
        assertThat(store.claim(Environment.PILOT)).isPresent();
        time.set(NOW.plusSeconds(91));
        try (var provider = new MockGitHub(Reply.SUCCESS); var client = HttpClient.newHttpClient()) {
            var delivery = provider.delivery(client);
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).state()).isEqualTo(State.MANUAL);
            assertThat(store.get(incident).errorCode()).isEqualTo("LOOKUP_NOT_FOUND");
            store.recheckOrRetry(incident, null);
            assertThat(delivery.processNext()).isTrue();
            assertThat(store.get(incident).state()).isEqualTo(State.MANUAL);
            assertThat(provider.creates.get()).isZero();
            assertThat(provider.lookups.get()).isEqualTo(2);
        }
    }

    @Test
    void samplesAnUnavailableHttpServiceAndPersistsItsEventsAcrossMonitorRestart() throws Exception {
        var response = new AtomicInteger(503);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health", request -> respond(request, response.get(),
                response.get() == 200 ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}"));
        server.start();
        URI target = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/actuator/health");
        Path state = folder.resolve("monitor.json");
        try (var client = HttpClient.newHttpClient()) {
            try (var monitor = new HealthMonitor(state, json, clock, Environment.PILOT, 3, 2)) {
                for (int sample = 0; sample < 2; sample++) monitor.sample(HealthMonitor.healthy(target, client, json));
                monitor.deliverPending(store);
                assertThat(jdbc.queryForList("SELECT id FROM incidents", UUID.class)).isEmpty();
            }
            try (var monitor = new HealthMonitor(state, json, clock, Environment.PILOT, 3, 2)) {
                monitor.sample(HealthMonitor.healthy(target, client, json));
                com.oneul.shareroom.RecoveryDrill.mark("monitor third failed health probe recorded");
                response.set(200);
                for (int sample = 0; sample < 2; sample++) monitor.sample(HealthMonitor.healthy(target, client, json));
            }
            assertThat(jdbc.queryForList("SELECT id FROM incidents", UUID.class)).isEmpty();
            try (var monitor = new HealthMonitor(state, json, clock, Environment.PILOT, 3, 2)) {
                monitor.deliverPending(store);
                monitor.deliverPending(store);
                assertThat(store.get(onlyIncident()).recoveredAt()).isNotNull();
                com.oneul.shareroom.RecoveryDrill.mark("monitor incident and recovery persisted after two healthy probes");
                assertThat(store.history(onlyIncident())).extracting(Action::action)
                        .containsExactly("RECOVERY_CONFIRMED", "MONITOR_RECOVERED", "MONITOR_DETECTED");
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void keepsMeetingFailureAcrossPausedPostgresAndDeduplicatesAfterRecovery() throws Exception {
        var db = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl() + (POSTGRES.getJdbcUrl().contains("?") ? "&" : "?") + "socketTimeout=2&connectTimeout=2&loginTimeout=4&sslmode=disable",
                POSTGRES.getUsername(), POSTGRES.getPassword());
        var storeForRelay = new IncidentStore(new JdbcTemplate(db),
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(db), clock);
        var queue = new MeetingFailureQueue(storeForRelay, clock, Environment.PILOT, folder.toString());
        UUID owner = UUID.randomUUID(), request = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'fixture')",
                owner, owner.toString());
        var receipt = folder.resolve("PILOT").resolve(NOW.toEpochMilli() + "_" + owner + "_" + request + ".pending");
        var docker = POSTGRES.getDockerClient();
        try {
            docker.pauseContainerCmd(POSTGRES.getContainerId()).exec();
            try {
                assertThat(queue.record(request, owner)).isTrue();
                queue.drain();
                assertThat(receipt).exists();
            } finally {
                docker.unpauseContainerCmd(POSTGRES.getContainerId()).exec();
            }
            queue.drain();
            assertThat(receipt).doesNotExist();
            var id = store.incidentForReference(request);
            assertThat(queue.record(request, owner)).isTrue();
            queue.drain();
            assertThat(store.incidentForReference(request)).isEqualTo(id);
        } finally {
            queue.stop();
            jdbc.update("DELETE FROM accounts WHERE id=?", owner);
        }
    }

    @Test
    void delayedReceiptsKeepTheRecoveryThatClosedTheirEpisode() {
        UUID owner = UUID.randomUUID();
        jdbc.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'fixture')",
                owner, owner.toString());
        try {
            UUID first = UUID.randomUUID(), later = UUID.randomUUID(), delayed = UUID.randomUUID();
            store.recordMeetingFailure(Environment.PILOT, first, owner, NOW.minusSeconds(10));
            UUID recovered = store.incidentForReference(first);
            store.recover(recovered, owner);
            time.set(NOW.plusSeconds(20));
            store.recordMeetingFailure(Environment.PILOT, later, owner, NOW.plusSeconds(10));
            store.recordMeetingFailure(Environment.PILOT, delayed, owner, NOW.minusSeconds(15));
            assertThat(store.incidentForReference(delayed)).isEqualTo(recovered);
            assertThat(store.meetingFailureStatus(delayed, owner).recovered()).isTrue();
            assertThat(store.meetingFailureStatus(later, owner).recovered()).isFalse();
        } finally {
            jdbc.update("DELETE FROM incident_actions WHERE actor_id=?", owner);
            jdbc.update("DELETE FROM accounts WHERE id=?", owner);
        }
    }

    private void detect(UUID episode) { store.observe(Environment.PILOT, new Observation(episode, time.get(), false)); }
    private void recover(UUID episode) { store.observe(Environment.PILOT, new Observation(episode, time.get(), true)); }
    private UUID onlyIncident() {
        return jdbc.queryForObject("SELECT id FROM incidents", UUID.class);
    }

    private static void respond(HttpExchange request, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(status, bytes.length);
        try (request) { request.getResponseBody().write(bytes); }
    }

    enum Reply { SUCCESS, RATE_LIMIT, DENIED, LOST_WITH_RECEIPT }

    private final class MockGitHub implements AutoCloseable {
        private final HttpServer server;
        private final KeyPair key;
        private final AtomicReference<Reply> next;
        private final AtomicReference<ObjectNode> issue = new AtomicReference<>();
        private final AtomicInteger creates = new AtomicInteger();
        private final AtomicInteger lookups = new AtomicInteger();

        MockGitHub(Reply first) throws Exception {
            next = new AtomicReference<>(first);
            var keys = KeyPairGenerator.getInstance("RSA");
            keys.initialize(2048);
            key = keys.generateKeyPair();
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/app/installations/42/access_tokens", this::token);
            server.createContext("/repos/ops-fixture/incidents/issues", this::issues);
            server.start();
        }

        IncidentDelivery delivery(HttpClient client) {
            return new IncidentDelivery(store, new GitHubIssues(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "ops-fixture/incidents", 41, 42, key.getPrivate(), client, json, clock), Environment.PILOT, clock);
        }

        private void token(HttpExchange request) throws IOException {
            var authorization = request.getRequestHeaders().getFirst("Authorization");
            try {
                var parts = authorization.substring("Bearer ".length()).split("\\.");
                var claims = json.readTree(Base64.getUrlDecoder().decode(parts[1]));
                var verify = Signature.getInstance("SHA256withRSA");
                verify.initVerify(key.getPublic());
                verify.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
                assertThat(verify.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
                assertThat(claims.path("iss").asString()).isEqualTo("41");
                var requested = json.readTree(request.getRequestBody());
                assertThat(requested.path("repositories").get(0).asString()).isEqualTo("incidents");
                assertThat(requested.path("permissions").path("issues").asString()).isEqualTo("write");
            } catch (Exception | AssertionError invalid) {
                respond(request, 401, "{}");
                return;
            }
            respond(request, 201, "{\"token\":\"token-fixture\",\"expires_at\":\"" + time.get().plusSeconds(3600) + "\"}");
        }

        private void issues(HttpExchange request) throws IOException {
            if (!"Bearer token-fixture".equals(request.getRequestHeaders().getFirst("Authorization"))) {
                respond(request, 401, "{}");
                return;
            }
            if (request.getRequestMethod().equals("GET")) {
                lookups.incrementAndGet();
                var found = issue.get();
                respond(request, 200, found == null ? "[]" : "[" + json.writeValueAsString(found) + "]");
                return;
            }
            creates.incrementAndGet();
            var payload = json.readTree(request.getRequestBody());
            switch (next.get()) {
                case RATE_LIMIT -> {
                    request.getResponseHeaders().set("Retry-After", "120");
                    respond(request, 429, "{}");
                }
                case DENIED -> respond(request, 403, "{}");
                case SUCCESS, LOST_WITH_RECEIPT -> {
                    var accepted = json.createObjectNode().put("number", 77).put("body", payload.path("body").asString());
                    accepted.putObject("performed_via_github_app").put("id", 41);
                    issue.set(accepted);
                    if (next.get() == Reply.LOST_WITH_RECEIPT) request.close();
                    else respond(request, 201, json.writeValueAsString(accepted));
                }
            }
        }

        @Override public void close() { server.stop(0); }
    }
}
