package com.oneul.shareroom.incident;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.time.Clock;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.ObjectMapper;

/** Fixed local GitHub API fixture. No caller-supplied host, repository, assignee or credentials. */
final class LocalOnCall implements AutoCloseable {
    private static final String ASSIGNEE = "oncall-fixture";
    private final HttpServer server;
    private final ObjectMapper json;
    private final Clock clock;
    private final String token = UUID.randomUUID().toString();
    private final AtomicInteger assignments = new AtomicInteger();
    private final IncidentDelivery delivery;
    private final UUID expected;

    LocalOnCall(UUID expected, IncidentStore store, HttpClient client, ObjectMapper json, Clock clock) throws Exception {
        this.json = json;
        this.clock = clock;
        this.expected = expected;
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/app/installations/42/access_tokens", this::installation);
        server.createContext("/repos/ops-fixture/incidents/issues", this::issue);
        var origin = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        var github = new GitHubIssues(origin, "ops-fixture/incidents", 41, 42, generator.generateKeyPair().getPrivate(),
                client, json, clock, ASSIGNEE);
        delivery = new IncidentDelivery(store, github, IncidentData.Environment.LOCAL, clock);
        server.start();
    }

    private void installation(HttpExchange request) throws IOException {
        try (request) {
            var scope = json.readTree(request.getRequestBody());
            if (!request.getRequestMethod().equals("POST") || scope.path("repositories").size() != 1
                    || !"incidents".equals(scope.path("repositories").path(0).asString(""))
                    || !"write".equals(scope.path("permissions").path("issues").asString(""))) {
                request.sendResponseHeaders(403, -1);
                return;
            }
            reply(request, Map.of("token", token, "expires_at", clock.instant().plusSeconds(3600).toString()));
        }
    }

    private void issue(HttpExchange request) throws IOException {
        try (request) {
            var payload = json.readTree(request.getRequestBody());
            var body = payload.path("body").asString("");
            if (!request.getRequestMethod().equals("POST")
                    || !("Bearer " + token).equals(request.getRequestHeaders().getFirst("Authorization"))
                    || !body.contains("DELIVERY_DELAY") || !body.contains("PUSH")
                    || !body.contains(expected.toString()) || payload.path("assignees").size() != 1
                    || !ASSIGNEE.equals(payload.path("assignees").path(0).asString(""))
                    || assignments.incrementAndGet() != 1) {
                request.sendResponseHeaders(400, -1);
                return;
            }
            reply(request, Map.of("number", 77, "assignees", new Object[]{Map.of("login", ASSIGNEE)}));
        }
    }

    private void reply(HttpExchange request, Object response) throws IOException {
        byte[] bytes = json.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
        request.getResponseHeaders().set("Content-Type", "application/json");
        request.sendResponseHeaders(201, bytes.length);
        request.getResponseBody().write(bytes);
    }

    int assignments() { return assignments.get(); }
    boolean deliver() throws InterruptedException { return delivery.processNext(); }
    @Override public void close() { server.stop(0); }
}
