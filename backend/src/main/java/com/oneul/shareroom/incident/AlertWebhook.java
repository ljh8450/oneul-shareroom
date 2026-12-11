package com.oneul.shareroom.incident;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.incident.IncidentData.Environment;

/** Private endpoint run by the incident relay, independent of the application HTTP server. */
final class AlertWebhook implements AutoCloseable {
    private static final String PATH = "/internal/alertmanager";
    private static final String ALERT = "ShareRoomPushBacklog";
    private static final int MAX_BODY = 65_536;
    private final HttpServer server;
    private final byte[] authorization;
    private final IncidentStore store;
    private final Environment environment;
    private final Clock clock;
    private final ObjectMapper json;
    private final RecoveryCheck clear;

    AlertWebhook(InetSocketAddress address, String token, IncidentStore store, Environment environment,
            Clock clock, ObjectMapper json, RecoveryCheck clear) throws IOException {
        if (token.length() < 32 || !token.matches("[A-Za-z0-9._~-]+")) {
            throw new IllegalArgumentException("Invalid incident alert token");
        }
        authorization = ("Bearer " + token).getBytes(StandardCharsets.US_ASCII);
        this.store = store;
        this.environment = environment;
        this.clock = clock;
        this.json = json;
        this.clear = clear;
        server = HttpServer.create(address, 8);
        server.createContext(PATH, this::handle);
        server.start();
    }

    int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange request) throws IOException {
        try (request) {
            request.sendResponseHeaders(status(request), -1);
        }
    }

    private int status(HttpExchange request) {
        if (!PATH.equals(request.getRequestURI().getRawPath())) return 404;
        if (!"POST".equals(request.getRequestMethod())) return 405;
        var header = request.getRequestHeaders().getFirst("Authorization");
        if (header == null || !MessageDigest.isEqual(authorization, header.getBytes(StandardCharsets.UTF_8))) return 401;
        try {
            byte[] body = request.getRequestBody().readNBytes(MAX_BODY + 1);
            if (body.length > MAX_BODY) return 413;
            var batch = json.readTree(body);
            var alerts = batch.path("alerts");
            if (batch.path("truncatedAlerts").asInt(0) != 0 || !alerts.isArray() || alerts.size() != 1) return 400;
            var alert = alerts.get(0);
            if (!ALERT.equals(alert.path("labels").path("alertname").asString(""))) return 400;
            var state = alert.path("status").asString("");
            if (!"firing".equals(state) && !"resolved".equals(state)) return 400;
            var started = Instant.parse(alert.path("startsAt").asString(""));
            var now = clock.instant();
            if (started.isBefore(Instant.EPOCH) || started.isAfter(now.plusSeconds(60))) return 400;
            boolean resolved = "resolved".equals(state);
            if (resolved && store.deliveryAlertResolutionPending(environment, started) && !clear.isClear()) return 503;
            store.observeDeliveryAlert(environment, started, resolved, now);
            return 204;
        } catch (JacksonException | DateTimeParseException invalid) {
            return 400;
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            return 503;
        } catch (IOException | RuntimeException failed) {
            return 503;
        }
    }

    static RecoveryCheck prometheus(URI origin, HttpClient client, ObjectMapper json) {
        String scheme = origin.getScheme();
        if (!("http".equals(scheme) || "https".equals(scheme)) || origin.getHost() == null
                || origin.getRawUserInfo() != null || origin.getRawQuery() != null || origin.getRawFragment() != null
                || !origin.getRawPath().isEmpty() && !origin.getRawPath().equals("/")) {
            throw new IllegalArgumentException("Invalid incident Prometheus origin");
        }
        var uri = origin.resolve("/api/v1/query?query=" + URLEncoder.encode("""
                shareroom:push_backlog_clear and on() (time() - timestamp(shareroom:push_backlog_clear) < 45)
                """.strip(), StandardCharsets.UTF_8));
        return () -> {
            var response = client.send(HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) return false;
            var data = json.readTree(response.body());
            var results = data.path("data").path("result");
            return "success".equals(data.path("status").asString("")) && results.size() == 1
                    && "1".equals(results.get(0).path("value").path(1).asString(""));
        };
    }

    @Override
    public void close() {
        server.stop(0);
    }

    @FunctionalInterface
    interface RecoveryCheck {
        boolean isClear() throws IOException, InterruptedException;
    }
}
