package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.oneul.shareroom.auth.OidcSessionIntegrationTest.formValue;
import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@ActiveProfiles("pilot")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "google.client.id=false", "spring.flyway.enabled=true", "SHAREROOM_PUBLIC_ORIGIN=https://pilot.example.org",
        "SHAREROOM_PILOT_ALLOWED_EMAILS=pilot-member@example.org"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class PilotAccessIntegrationTest {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @LocalServerPort
    private int port;
    @Autowired
    private OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired
    private JdbcTemplate jdbc;

    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void allowsAParticipantAndKeepsOperatorEndpointsPrivate() throws Exception {
        assertThat(get("/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/env", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/operator/tickets", null).statusCode()).isEqualTo(401);

        var permitted = signIn("pilot-member");
        assertThat(URI.create(location(permitted)).getPath()).isEqualTo("/");
        var cookie = sessionCookie(permitted).split(";", 2)[0];
        assertThat(get("/api/me", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/api/today", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/health/db", cookie).statusCode()).isEqualTo(403);
        assertThat(get("/api/operator/tickets", cookie).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name IS NOT NULL",
                Integer.class)).isEqualTo(1);

        var denied = signIn("pilot-outsider");
        assertThat(URI.create(location(denied)).getQuery()).isEqualTo("login=failed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isEqualTo(1);
    }

    private HttpResponse<String> signIn(String subject) throws Exception {
        var start = get("/oauth2/authorization/google", null);
        assertThat(start.statusCode()).isEqualTo(302);
        var session = sessionCookie(start);
        assertThat(session).contains("; Secure", "; HttpOnly", "; SameSite=Lax");
        var query = URI.create(location(start)).getRawQuery();
        var code = provider.issueCode(subject, subject, formValue(query, "nonce"));
        var callback = get("/login/oauth2/code/google?code=" + code + "&state=" + formValue(query, "state"),
                session.split(";", 2)[0]);
        assertThat(callback.statusCode()).isEqualTo(302);
        return callback;
    }

    private HttpResponse<String> get(String path, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String location(HttpResponse<?> response) {
        return response.headers().firstValue("location").orElseThrow();
    }

    private static String sessionCookie(HttpResponse<?> response) {
        return response.headers().allValues("set-cookie").stream().filter(value -> value.startsWith("SESSION="))
                .findFirst().orElseThrow();
    }
}
