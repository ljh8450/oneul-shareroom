package com.oneul.shareroom.incident;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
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
import java.util.concurrent.atomic.AtomicBoolean;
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
@org.springframework.test.annotation.DirtiesContext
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
        jdbc.update("DELETE FROM incident_delivery_alerts");
        jdbc.update("DELETE FROM incident_actions");
        jdbc.update("DELETE FROM incident_monitor_events");
        jdbc.update("DELETE FROM incidents");
        jdbc.update("DELETE FROM incident_relay_gate");
    }

    @Test
    void firstPollClaimsReadyWorkEvenWhenPostgresRoundsUpTheClock() {
        detect(UUID.randomUUID());
        var instant = NOW.plusNanos(999);
        time.set(instant);
        // Reproduce the old comparison independently, using this driver's actual timestamp encoding.
        var roundTrip = jdbc.queryForObject("SELECT CAST(? AS timestamptz)", java.sql.Timestamp.class,
                java.sql.Timestamp.from(instant));
        assertThat(roundTrip.toInstant()).isEqualTo(NOW.plusNanos(1_000)).isAfter(instant);
        var initial = store.claim(Environment.PILOT).orElseThrow();
        assertThat(initial.incident().id()).isEqualTo(onlyIncident());
        assertThat(initial.incident().attemptCount()).isOne();
        assertThat(store.claim(Environment.PILOT)).isEmpty();
    }

    @Test
    void existingGateDoesNotOpenEvenOneNanosecondBeforeTheDeadline() {
        detect(UUID.randomUUID());
        var until = NOW.plusSeconds(3);
        jdbc.update("INSERT INTO incident_relay_gate VALUES (?, ?)", Environment.PILOT.name(),
                java.sql.Timestamp.from(until));
        time.set(until.minusNanos(1));
        assertThat(store.claim(Environment.PILOT)).isEmpty();
        assertThat(store.get(onlyIncident()).attemptCount()).isZero();
        time.set(until);
        assertThat(store.claim(Environment.PILOT)).isPresent();
        assertThat(store.get(onlyIncident()).attemptCount()).isOne();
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
        var queue = new MeetingFailureQueue(storeForRelay, clock, Environment.PILOT, folder.toString(),
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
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

    @Test
    void receivesBacklogAndHealthAlertsWithoutDuplicateAssigneeNotifications() throws Exception {
        var clear = new AtomicBoolean(false);
        var token = UUID.randomUUID().toString();
        Path state = folder.resolve("cold-start.json");
        try (var client = HttpClient.newHttpClient();
             var webhook = new AlertWebhook(new InetSocketAddress("127.0.0.1", 0), token, store, Environment.PILOT,
                     clock, json, clear::get);
             var provider = new MockGitHub(Reply.SUCCESS);
             var monitor = new HealthMonitor(state, json, clock, Environment.PILOT, 5, 2)) {
            var sender = provider.delivery(client, "oncall-fixture");
            var started = NOW.minusSeconds(2).plusNanos(123_456_789);
            assertThat(alert(client, webhook, "wrong", "ShareRoomPushBacklog", "firing", started)).isEqualTo(401);
            assertThat(alert(client, webhook, token, "OtherAlert", "firing", started)).isEqualTo(400);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "firing", started)).isEqualTo(204);
            UUID push = onlyIncident();
            assertThat(store.get(push).kind()).isEqualTo(Kind.DELIVERY_DELAY);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "firing", started)).isEqualTo(204);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "resolved", started)).isEqualTo(503);
            assertThat(store.get(push).recoveredAt()).isNull();
            assertThat(sender.processNext()).isTrue();
            assertThat(sender.processNext()).isFalse();
            assertThat(provider.issue.get().path("assignees").get(0).path("login").asString()).isEqualTo("oncall-fixture");
            assertThat(provider.issue.get().path("body").asString()).doesNotContain("synthetic-raw-label");
            assertThat(store.get(push).errorCode()).isNull();

            // Alertmanager reevaluation or restart can give repeated firing a newer start time.
            var replacement = started.plusSeconds(1);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "firing", replacement)).isEqualTo(204);
            assertThat(onlyIncident()).isEqualTo(push);
            clear.set(true);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "resolved", started)).isEqualTo(204);
            assertThat(store.get(push).recoveredAt()).isNull();
            time.set(NOW.plusSeconds(10));
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "resolved", replacement)).isEqualTo(204);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "firing", replacement)).isEqualTo(204);
            assertThat(store.get(push).recoveredAt()).isEqualTo(time.get());
            assertThat(store.history(push)).extracting(Action::action)
                    .containsExactly("RECOVERY_CONFIRMED", "MONITOR_RECOVERED", "LINKED", "ISSUE_REQUEST_STARTED", "MONITOR_DETECTED");

            // Four stalled probes followed by a good one represent a cold startup within the pilot tolerance.
            for (int sample = 0; sample < 4; sample++) monitor.sample(false);
            monitor.sample(true);
            monitor.deliverPending(store);
            assertThat(onlyIncident()).isEqualTo(push);
            for (int sample = 0; sample < 6; sample++) monitor.sample(false);
            monitor.deliverPending(store);
            var outage = jdbc.queryForObject("SELECT id FROM incidents WHERE kind='UNAVAILABLE'", UUID.class);
            assertThat(outage).isNotEqualTo(push);
            assertThat(sender.processNext()).isTrue();
            assertThat(sender.processNext()).isFalse();
            assertThat(provider.creates.get()).isEqualTo(2);
            assertThat(provider.issue.get().path("assignees").get(0).path("login").asString()).isEqualTo("oncall-fixture");
            time.set(NOW.plusSeconds(20));
            monitor.sample(true);
            monitor.deliverPending(store);
            assertThat(store.get(outage).recoveredAt()).isNull();
            monitor.sample(true);
            monitor.deliverPending(store);
            assertThat(store.get(outage).recoveredAt()).isEqualTo(time.get());
            assertThat(store.history(outage)).extracting(Action::action).contains("MONITOR_DETECTED", "LINKED", "MONITOR_RECOVERED");
        }
    }

    @Test
    void recordsAnAlertResolvedBeforeItsFiringWebhook() throws Exception {
        var token = UUID.randomUUID().toString();
        try (var client = HttpClient.newHttpClient();
             var webhook = new AlertWebhook(new InetSocketAddress("127.0.0.1", 0), token, store, Environment.PILOT,
                     clock, json, () -> true);
             var provider = new MockGitHub(Reply.SUCCESS)) {
            var started = NOW.minusSeconds(120);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "resolved", started)).isEqualTo(204);
            var incident = onlyIncident();
            assertThat(store.get(incident).detectedAt()).isEqualTo(started);
            assertThat(store.get(incident).recoveredAt()).isEqualTo(NOW);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "firing", started)).isEqualTo(204);
            assertThat(alert(client, webhook, token, "ShareRoomPushBacklog", "resolved", started)).isEqualTo(204);
            assertThat(onlyIncident()).isEqualTo(incident);
            assertThat(store.history(incident)).extracting(Action::action)
                    .containsExactly("RECOVERY_CONFIRMED", "MONITOR_RECOVERED", "MONITOR_DETECTED");
            var sender = provider.delivery(client, "oncall-fixture");
            assertThat(sender.processNext()).isTrue();
            assertThat(sender.processNext()).isFalse();
            assertThat(provider.creates.get()).isEqualTo(1);
        }
    }

    @Test
    void keepsIssueLinkAndRecordsThatGitHubDidNotApplyTheAssignee() throws Exception {
        detect(UUID.randomUUID());
        try (var provider = new MockGitHub(Reply.ASSIGNEE_IGNORED); var client = HttpClient.newHttpClient()) {
            assertThat(provider.delivery(client, "oncall-fixture").processNext()).isTrue();
            var incident = store.get(onlyIncident());
            assertThat(incident.state()).isEqualTo(State.LINKED);
            assertThat(incident.errorCode()).isEqualTo("GITHUB_ASSIGNEE_NOT_APPLIED");
        }
    }

    private int alert(HttpClient client, AlertWebhook webhook, String token, String name, String status, Instant started)
            throws IOException, InterruptedException {
        var body = json.createObjectNode();
        var alert = body.putArray("alerts").addObject().put("status", status).put("startsAt", started.toString());
        alert.putObject("labels").put("alertname", name).put("example", "synthetic-raw-label");
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + webhook.port() + "/internal/alertmanager"))
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body.toString())).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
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

    enum Reply { SUCCESS, RATE_LIMIT, DENIED, LOST_WITH_RECEIPT, ASSIGNEE_IGNORED }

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
            return delivery(client, null);
        }

        IncidentDelivery delivery(HttpClient client, String assignee) {
            return new IncidentDelivery(store, new GitHubIssues(URI.create("http://127.0.0.1:" + server.getAddress().getPort()),
                    "ops-fixture/incidents", 41, 42, key.getPrivate(), client, json, clock, assignee), Environment.PILOT, clock);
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
                case SUCCESS, LOST_WITH_RECEIPT, ASSIGNEE_IGNORED -> {
                    var accepted = json.createObjectNode().put("number", 77).put("body", payload.path("body").asString());
                    accepted.putObject("performed_via_github_app").put("id", 41);
                    if (next.get() != Reply.ASSIGNEE_IGNORED) {
                        var assignees = accepted.putArray("assignees");
                        for (var name : payload.path("assignees")) assignees.addObject().put("login", name.asString());
                    }
                    issue.set(accepted);
                    if (next.get() == Reply.LOST_WITH_RECEIPT) request.close();
                    else respond(request, 201, json.writeValueAsString(accepted));
                }
            }
        }

        @Override public void close() { server.stop(0); }
    }
}
