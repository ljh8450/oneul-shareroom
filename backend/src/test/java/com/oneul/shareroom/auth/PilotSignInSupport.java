package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static com.oneul.shareroom.auth.OidcSessionIntegrationTest.formValue;
import static org.assertj.core.api.Assertions.assertThat;

abstract class PilotSignInSupport {
    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @LocalServerPort
    private int port;
    @Autowired
    private OidcSessionIntegrationTest.MockOidcProvider provider;
    @Autowired
    protected JdbcTemplate jdbc;

    private final HttpClient client = HttpClient.newHttpClient();

    protected HttpResponse<String> signIn(String subject) throws Exception {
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

    protected HttpResponse<String> get(String path, String cookie) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (cookie != null) {
            request.header("Cookie", cookie);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected static String location(HttpResponse<?> response) {
        return response.headers().firstValue("location").orElseThrow();
    }

    protected static String sessionCookie(HttpResponse<?> response) {
        return response.headers().allValues("set-cookie").stream().filter(value -> value.startsWith("SESSION="))
                .findFirst().orElseThrow();
    }
}
