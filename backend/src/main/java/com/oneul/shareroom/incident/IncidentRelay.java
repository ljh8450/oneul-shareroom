package com.oneul.shareroom.incident;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import tools.jackson.databind.json.JsonMapper;

import static com.oneul.shareroom.incident.IncidentData.Environment;

/** Runs outside the application JVM and uses the application database after the application has applied Flyway migrations. */
public final class IncidentRelay {
    private static final Logger LOG = LoggerFactory.getLogger(IncidentRelay.class);

    private IncidentRelay() {}

    public static void main(String[] args) {
        try {
            run();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            // Configuration and provider errors can include credentials in exception messages.
            LOG.error("Incident relay startup failed ({})", failure.getClass().getSimpleName());
            System.exit(1);
        }
    }

    private static void run() throws Exception {
        var clock = Clock.systemUTC();
        var json = JsonMapper.builder().findAndAddModules().build();
        var environment = Environment.valueOf(System.getenv().getOrDefault("SHAREROOM_INCIDENT_ENVIRONMENT", "LOCAL"));
        String repo = System.getenv("SHAREROOM_INCIDENT_GITHUB_REPOSITORY");
        String health = System.getenv("SHAREROOM_INCIDENT_HEALTH_URL");
        String alertTokenFile = System.getenv("SHAREROOM_INCIDENT_ALERT_TOKEN_FILE");
        if (repo == null && health == null && alertTokenFile == null) {
            throw new IllegalArgumentException("Configure GitHub, public health or an alert receiver");
        }

        var config = new HikariConfig();
        config.setJdbcUrl(required("SPRING_DATASOURCE_URL"));
        config.setUsername(required("SPRING_DATASOURCE_USERNAME"));
        config.setPassword(required("SPRING_DATASOURCE_PASSWORD"));
        config.setMaximumPoolSize(3);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(4_000);
        config.setInitializationFailTimeout(-1);
        try (var db = new HikariDataSource(config);
             var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(4))
                     .followRedirects(HttpClient.Redirect.NEVER).build();
             var monitor = health == null ? null : new HealthMonitor(Path.of(required("SHAREROOM_INCIDENT_MONITOR_STATE")),
                     json, clock, environment, count("SHAREROOM_INCIDENT_FAILURE_SAMPLES", environment == Environment.PILOT ? 5 : 3),
                     count("SHAREROOM_INCIDENT_RECOVERY_SAMPLES", 2));
             var tasks = Executors.newScheduledThreadPool(2)) {
            var jdbc = new JdbcTemplate(db);
            jdbc.setQueryTimeout(10);
            var store = new IncidentStore(jdbc, new JdbcTransactionManager(db), clock);
            if (repo != null) {
                var github = new GitHubIssues(URI.create("https://api.github.com"), repo,
                        Long.parseLong(required("SHAREROOM_INCIDENT_GITHUB_APP_ID")),
                        Long.parseLong(required("SHAREROOM_INCIDENT_GITHUB_INSTALLATION_ID")),
                        GitHubIssues.privateKey(Files.readString(Path.of(required("SHAREROOM_INCIDENT_GITHUB_KEY_FILE")))),
                        client, json, clock, System.getenv("SHAREROOM_INCIDENT_GITHUB_ASSIGNEE"));
                var delivery = new IncidentDelivery(store, github, environment, clock);
                tasks.scheduleWithFixedDelay(() -> runOne(delivery::processNext), 0, 2, TimeUnit.SECONDS);
            }
            if (monitor != null) {
                var url = URI.create(health);
                if (url.getHost() == null || url.getRawUserInfo() != null || !("https".equals(url.getScheme())
                        || environment == Environment.LOCAL && "http".equals(url.getScheme()))) {
                    throw new IllegalArgumentException("Invalid incident health URL");
                }
                tasks.scheduleWithFixedDelay(() -> runOne(() -> {
                    monitor.sample(HealthMonitor.healthy(url, client, json));
                    monitor.deliverPending(store);
                }), 0, count("SHAREROOM_INCIDENT_HEALTH_INTERVAL_SECONDS", 60), TimeUnit.SECONDS);
            }
            try (var webhook = alertTokenFile == null ? null : new AlertWebhook(
                    new InetSocketAddress(System.getenv().getOrDefault("SHAREROOM_INCIDENT_ALERT_BIND", "127.0.0.1"),
                            count("SHAREROOM_INCIDENT_ALERT_PORT", 8081)),
                    Files.readString(Path.of(alertTokenFile)).strip(), store, environment, clock, json,
                    AlertWebhook.prometheus(URI.create(required("SHAREROOM_INCIDENT_PROMETHEUS_URL")), client, json))) {
                LOG.info("Incident relay running for {}", environment);
                var stopped = new CountDownLatch(1);
                Runtime.getRuntime().addShutdownHook(new Thread(stopped::countDown));
                stopped.await();
                tasks.shutdownNow();
            }
        }
    }

    private static void runOne(Loop body) {
        try {
            body.run();
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } catch (Exception failure) {
            LOG.warn("Incident relay iteration failed ({})", failure.getClass().getSimpleName());
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing incident relay configuration");
        return value;
    }

    private static int count(String name, int fallback) {
        int value = Integer.parseInt(System.getenv().getOrDefault(name, Integer.toString(fallback)));
        if (value < 1) throw new IllegalArgumentException("Invalid incident relay interval or threshold");
        return value;
    }

    private interface Loop { void run() throws Exception; }
}
