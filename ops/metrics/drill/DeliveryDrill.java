package com.oneul.shareroom.incident;

import com.oneul.shareroom.push.infrastructure.InteractionFixture;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.support.JdbcTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import static com.oneul.shareroom.incident.IncidentData.*;

/** A single synthetic delivery through the production scraper, rules, webhook, store and issue client. */
public final class DeliveryDrill {
    private static final URI PROMETHEUS = URI.create("http://prometheus:9090");
    private static final String BACKLOG = "shareroom_push_backlog{job=\"shareroom\",queue=\"interaction\"}";
    private static final String AGE = "shareroom_push_oldest_delay_seconds{job=\"shareroom\",queue=\"interaction\"}";
    private static final String PENDING = "ALERTS{alertname=\"ShareRoomPushBacklog\",alertstate=\"pending\"}";
    private static final String FIRING = "ALERTS{alertname=\"ShareRoomPushBacklog\",alertstate=\"firing\"}";
    private final JsonMapper json = JsonMapper.builder().findAndAddModules().build();
    private final Clock clock = Clock.systemUTC();
    private final HttpClient client;
    private final JdbcTemplate db;
    private final IncidentStore store;
    private final Map<String,Object> report = new LinkedHashMap<>();
    private String phase = "startup";
    private long started;

    private DeliveryDrill(HttpClient client) {
        this.client = client;
        var source = new DriverManagerDataSource("jdbc:postgresql://postgres:5432/metrics?connectTimeout=4&socketTimeout=8",
                "metrics", "metrics-local");
        db = new JdbcTemplate(source);
        db.setQueryTimeout(6);
        store = new IncidentStore(db, new JdbcTransactionManager(source), clock);
    }

    public static void main(String[] args) {
        DeliveryDrill drill = null;
        try (var client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(4)).build()) {
            drill = new DeliveryDrill(client);
            drill.run();
            System.out.println("DELIVERY_DRILL " + drill.json.writeValueAsString(drill.report));
        } catch (Exception | AssertionError failed) {
            System.err.println("DRILL_FAILED " + (drill == null ? "startup" : drill.phase));
            System.exit(1);
        }
    }

    private void run() throws Exception {
        var check = AlertWebhook.prometheus(PROMETHEUS, client, json);
        var confirmations = new AtomicInteger();
        var token = Files.readString(Path.of("/run/secrets/INCIDENT_ALERT_TOKEN")).strip();
        try (var webhook = new AlertWebhook(new InetSocketAddress("0.0.0.0", 8081), token, store,
                Environment.LOCAL, clock, json, () -> {
                    if (!check.isClear()) return false;
                    confirmations.incrementAndGet();
                    return true;
                })) {
            await("baseline", 145, () -> {
                try {
                    return query("up{job=\"shareroom\"}") == 1 && query("shareroom:push_backlog_clear") == 1
                            && query("sum(shareroom_push_backlog{job=\"shareroom\"})") == 0;
                } catch (IOException booting) { return false; }
            });
            require(count("SELECT count(*) FROM incidents") == 0);
            require(count("SELECT count(*) FROM interaction_push") == 0);
            require(count("SELECT count(*) FROM flyway_schema_history WHERE version='48' AND success") == 1);
            phase = "enqueue";
            var event = new InteractionFixture(db, json);
            started = System.nanoTime();
            event.enqueue();
            await("queued", 90, () -> query(BACKLOG) == 1);
            record("queuedMs");
            require(query(AGE) < 300 && Double.isNaN(query(PENDING)) && Double.isNaN(query(FIRING)));
            await("pending", 365, () -> query(PENDING) == 1);
            record("pendingMs");
            require(query(AGE) >= 300 && query("shareroom:push_backlog_clear") == 0);
            require(count("SELECT count(*) FROM incidents") == 0);
            await("firing", 165, () -> query(FIRING) == 1);
            record("firingMs");
            await("detected", 80, () -> count("SELECT count(*) FROM incidents") == 1);
            record("detectedMs");
            UUID incident = db.queryForObject("SELECT id FROM incidents", UUID.class);
            View detected = store.get(incident);
            require(detected.kind() == Kind.DELIVERY_DELAY && detected.component() == Component.PUSH
                    && detected.environment() == Environment.LOCAL && detected.recoveredAt() == null);
            require(count("""
                    SELECT count(*) FROM incident_delivery_alerts a
                    JOIN incident_monitor_events e USING (episode_id)
                    JOIN incidents i ON i.id=e.incident_id
                    WHERE a.environment='LOCAL' AND a.starts_at=i.detected_at AND e.recovered_at IS NULL
                    """) == 1);
            require(HealthMonitor.healthy(URI.create("http://app:8080/actuator/health"), client, json));

            phase = "receiver-start";
            try (var receiver = new LocalOnCall(incident, store, client, json, clock)) {
                phase = "initial-claim";
                require(receiver.deliver());
                phase = "receiver-accepted";
                require(receiver.assignments() == 1);
                phase = "issue-link";
                View linked = store.get(incident);
                require(linked.state() == State.LINKED && linked.errorCode() == null && linked.githubNumber() == 77L
                        && linked.attemptCount() == 1 && linked.recoveredAt() == null);
                record("assignedMs");
                phase = "alert-still-firing";
                require(query(BACKLOG) == 1 && query(FIRING) == 1 && confirmations.get() == 0);
                phase = "mock-push";
                int accepted = event.release();
                require(accepted == 1);
                record("acceptedMs");
                await("clear", 100, () -> query(BACKLOG) == 0 && query(AGE) == 0 && check.isClear());
                record("clearMs");
                // A clear sample alone cannot immediately end the alert during keep_firing_for.
                require(query(FIRING) == 1 && store.get(incident).recoveredAt() == null);
                await("resolved", 130, () -> store.get(incident).recoveredAt() != null);
                record("resolvedMs");
                require(Double.isNaN(query(FIRING)) && Double.isNaN(query(PENDING)) && confirmations.get() == 1);
                require(!receiver.deliver() && receiver.assignments() == 1);
                phase = "correlation";
                int incidents = count("SELECT count(*) FROM incidents");
                int resolved = count("""
                        SELECT count(*) FROM incident_delivery_alerts a
                        JOIN incidents i ON a.environment=i.environment AND a.starts_at=i.detected_at
                        JOIN incident_monitor_events e ON e.incident_id=i.id AND e.recovered_at=i.recovered_at
                        WHERE a.environment='LOCAL' AND a.episode_id IS NULL AND i.github_state='LINKED'
                        """);
                require(incidents == 1 && resolved == 1);
                require(store.history(incident).stream().map(Action::action).toList().equals(
                        List.of("RECOVERY_CONFIRMED", "MONITOR_RECOVERED", "LINKED", "ISSUE_REQUEST_STARTED", "MONITOR_DETECTED")));
                report.put("incidents", incidents);
                report.put("resolved", resolved);
                report.put("assignments", receiver.assignments());
                report.put("mockPushAccepted", accepted);
                report.put("sameIncident", true);
                report.put("operatorReceived", false);
            }
        }
    }

    private void record(String key) {
        report.put(key, (System.nanoTime() - started) / 1_000_000);
    }

    private int count(String sql) { return db.queryForObject(sql, Integer.class); }

    private double query(String expression) throws IOException, InterruptedException {
        var url = PROMETHEUS.resolve("/api/v1/query?query=" + URLEncoder.encode(expression, StandardCharsets.UTF_8));
        var response = client.send(HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(5)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("query");
        var body = json.readTree(response.body());
        var series = body.path("data").path("result");
        require("success".equals(body.path("status").asString("")) && series.isArray() && series.size() <= 1);
        if (series.size() == 0) return Double.NaN;
        double value = Double.parseDouble(series.path(0).path("value").path(1).asString());
        require(Double.isFinite(value));
        return value;
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException();
    }

    private void await(String step, int seconds, Condition condition) throws Exception {
        phase = step;
        var deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (!condition.met()) {
            require(System.nanoTime() < deadline);
            Thread.sleep(2000);
        }
    }

    @FunctionalInterface private interface Condition {
        boolean met() throws Exception;
    }
}
