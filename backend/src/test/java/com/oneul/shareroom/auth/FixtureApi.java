package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.auth.OidcSessionIntegrationTest.formValue;
import static com.oneul.shareroom.auth.PilotSignInSupport.location;
import static com.oneul.shareroom.auth.PilotSignInSupport.sessionCookie;
import static org.assertj.core.api.Assertions.assertThat;

/** One loopback transport, one independent Spring session and CSRF token per simulated user. */
final class FixtureApi implements AutoCloseable {
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).proxy(HttpClient.Builder.NO_PROXY).build();
    final ObjectMapper json;
    private final String origin;
    private final OidcSessionIntegrationTest.MockOidcProvider provider;

    @FunctionalInterface
    interface Observer {
        void record(String route, int status, long nanos, int bytes);
    }

    volatile Observer observe = (route, status, nanos, bytes) -> {};

    FixtureApi(int port, ObjectMapper json, OidcSessionIntegrationTest.MockOidcProvider provider) {
        this.json = json;
        this.provider = provider;
        this.origin = "http://127.0.0.1:" + port;
    }

    Session login(int n) throws Exception {
        var start = client.send(request("/oauth2/authorization/google").build(), HttpResponse.BodyHandlers.discarding());
        assertThat(start.statusCode()).isEqualTo(302);
        String query = URI.create(location(start)).getRawQuery();
        String code = provider.issueCode("load-" + n, "synthetic " + n, formValue(query, "nonce"));
        var finish = client.send(request("/login/oauth2/code/google?code=" + code + "&state=" + formValue(query, "state"))
                .header("Cookie", sessionCookie(start).split(";", 2)[0]).build(), HttpResponse.BodyHandlers.discarding());
        assertThat(finish.statusCode()).isEqualTo(302);
        assertThat(URI.create(location(finish)).getQuery()).isNull();
        return new Session(sessionCookie(finish).split(";", 2)[0]);
    }

    HttpRequest.Builder request(String path) {
        if (!path.startsWith("/")) throw new IllegalArgumentException("Local paths only");
        return HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(15));
    }

    final class Session {
        private final String cookie;
        private final String csrf;
        final UUID owner;

        Session(String cookie) throws Exception {
            this.cookie = cookie;
            csrf = get("csrf", "/api/csrf").get("token").asString();
            owner = UUID.fromString(get("me", "/api/me").get("id").asString());
        }

        JsonNode get(String route, String path) throws Exception {
            return exchange(route, "GET", path, null, null, 200);
        }

        JsonNode exchange(String route, String method, String path, UUID key, String body, int expected)
                throws Exception {
            return json.readTree(send(route, method, path, key, body, "application/json", expected));
        }

        byte[] send(String route, String method, String path, UUID key, String body, String type, int expected)
                throws Exception {
            var builder = authenticated(path);
            if (key != null) builder.header("Idempotency-Key", key.toString());
            if (body != null) builder.header("Content-Type", type);
            if (!method.equals("GET")) builder.header("X-CSRF-TOKEN", csrf);
            var request = builder.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            long start = System.nanoTime();
            HttpResponse<byte[]> response;
            try {
                response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            } catch (Exception error) {
                observe.record(route, 0, System.nanoTime() - start, 0);
                throw error;
            }
            observe.record(route, response.statusCode(), System.nanoTime() - start, response.body().length);
            assertThat(response.statusCode()).as(route).isEqualTo(expected);
            return response.body();
        }

        HttpRequest.Builder authenticated(String path) {
            return request(path).header("Cookie", cookie);
        }
    }

    @Override public void close() {
        client.close();
    }
}
