package com.oneul.shareroom.auth;

import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false", "spring.session.jdbc.cleanup-cron=-"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class OidcSessionIntegrationTest {
    private static final String CLIENT_ID = "test-client";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    @Container
    @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @LocalServerPort
    private int port;

    @Autowired
    private MockOidcProvider provider;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper json;

    @Test
    void linksRepeatedSignInsToOneInternalAccountAndPersistsTheSession() throws Exception {
        var first = signIn("repeat-subject", "스터디 멤버");
        var today = LocalDate.now(SEOUL);
        var firstResponse = first.get("/api/me");
        assertThat(firstResponse.statusCode()).isEqualTo(200);
        assertPrivateNoStore(firstResponse);
        var account = json.readTree(firstResponse.body());
        String accountId = account.get("id").asString();
        assertThat(UUID.fromString(accountId)).isNotNull();
        assertThat(account.get("displayName").asString()).isEqualTo("스터디 멤버");
        assertThat(account.get("timeZone").asString()).isEqualTo("Asia/Seoul");
        assertThat(account.get("today").asString()).isIn(today.toString(), LocalDate.now(SEOUL).toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name = ?",
                Long.class, accountId)).isEqualTo(1);

        var second = signIn("repeat-subject", "변경된 Google 이름");
        var repeated = json.readTree(second.get("/api/me").body());
        assertThat(repeated.get("id").asString()).isEqualTo(accountId);
        assertThat(repeated.get("displayName").asString()).isEqualTo("스터디 멤버");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE oidc_issuer = ? AND oidc_subject = ?",
                Long.class, provider.origin(), "repeat-subject")).isEqualTo(1);
    }

    @Test
    void requiresLoginAndRejectsExpiredSessions() throws Exception {
        var anonymous = new Browser();
        assertError(anonymous.get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(anonymous.get("/api/csrf"), 401, "AUTH_REQUIRED");
        assertError(anonymous.postLogout(null), 401, "AUTH_REQUIRED");

        var expired = signIn("expired-subject", "세션 만료 테스트");
        String accountId = json.readTree(expired.get("/api/me").body()).get("id").asString();
        assertThat(jdbc.update("""
                UPDATE spring_session SET last_access_time = 0, expiry_time = 0 WHERE principal_name = ?
                """, accountId)).isEqualTo(1);
        assertError(expired.get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(expired.postLogout("expired"), 401, "AUTH_REQUIRED");
    }

    @Test
    void rejectsInvalidCsrfWithoutLosingTheSessionAndDeletesItOnValidLogout() throws Exception {
        var browser = signIn("logout-subject", "로그아웃 테스트");
        var tokenResponse = browser.get("/api/csrf");
        assertThat(tokenResponse.statusCode()).isEqualTo(200);
        assertPrivateNoStore(tokenResponse);
        var token = json.readTree(tokenResponse.body());
        assertThat(token.get("headerName").asString()).isEqualTo("X-CSRF-TOKEN");
        assertThat(token.get("token").asString()).isNotBlank();

        assertError(browser.postLogout(null), 403, "CSRF_INVALID");
        assertError(browser.postLogout("wrong-token"), 403, "CSRF_INVALID");
        var authenticated = browser.get("/api/me");
        assertThat(authenticated.statusCode()).isEqualTo(200);
        String accountId = json.readTree(authenticated.body()).get("id").asString();
        String originalSessionCookie = browser.sessionCookie();

        var logout = browser.postLogout(token.get("token").asString());
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(logout.body()).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name = ?",
                Long.class, accountId)).isZero();
        assertError(browser.get("/api/me"), 401, "AUTH_REQUIRED");
        var replay = HttpRequest.newBuilder(app("/api/me"))
                .header("Cookie", "SESSION=" + originalSessionCookie).build();
        try (HttpClient client = HttpClient.newHttpClient()) {
            assertError(client.send(replay, HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
        }
    }

    private Browser signIn(String subject, String name) throws Exception {
        var browser = new Browser();
        var start = browser.get("/oauth2/authorization/google");
        assertThat(start.statusCode()).isEqualTo(302);
        assertThat(start.headers().allValues("set-cookie").getFirst())
                .contains("SESSION=", "HttpOnly", "SameSite=Lax");
        String anonymousSession = browser.sessionCookie();
        URI location = URI.create(start.headers().firstValue("location").orElseThrow());
        assertThat(formValue(location.getRawQuery(), "prompt")).isEqualTo("select_account");
        String nonce = formValue(location.getRawQuery(), "nonce");
        String state = formValue(location.getRawQuery(), "state");
        String code = provider.issueCode(subject, name, nonce);
        var callback = browser.get("/login/oauth2/code/google?code=" + code + "&state=" + state);
        assertThat(callback.statusCode()).isEqualTo(302);
        assertThat(URI.create(callback.headers().firstValue("location").orElseThrow()).getPath())
                .isEqualTo("/");
        assertThat(browser.sessionCookie()).isNotEqualTo(anonymousSession);
        return browser;
    }

    private URI app(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private void assertError(HttpResponse<String> response, int status, String code) {
        assertThat(response.statusCode()).isEqualTo(status);
        assertPrivateNoStore(response);
        var error = json.readTree(response.body());
        assertThat(error.get("code").asString()).isEqualTo(code);
        assertThat(error.get("requestId").asString()).isNotBlank();
    }

    private static void assertPrivateNoStore(HttpResponse<String> response) {
        assertThat(response.headers().firstValue("cache-control")).contains("private, no-store");
    }

    private static String formValue(String encoded, String key) {
        for (String item : encoded.split("&")) {
            var pair = item.split("=", 2);
            if (pair[0].equals(key)) {
                return URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("Missing form field: " + key);
    }

    private final class Browser {
        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        HttpResponse<String> get(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(app(path)).build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postLogout(String csrfToken) throws Exception {
            var request = HttpRequest.newBuilder(app("/api/logout"))
                    .POST(HttpRequest.BodyPublishers.noBody());
            if (csrfToken != null) {
                request.header("X-CSRF-TOKEN", csrfToken);
            }
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        String sessionCookie() {
            return cookies.getCookieStore().getCookies().stream()
                    .filter(cookie -> cookie.getName().equals("SESSION"))
                    .findFirst().orElseThrow().getValue();
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ProviderConfiguration {
        @Bean(destroyMethod = "close")
        MockOidcProvider provider() throws IOException, JOSEException {
            return new MockOidcProvider();
        }

        @Bean
        ClientRegistrationRepository registrations(MockOidcProvider provider) {
            var google = ClientRegistration.withRegistrationId("google")
                    .clientId(CLIENT_ID)
                    .clientSecret("test-secret")
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                    .scope("openid", "profile")
                    .issuerUri(provider.origin())
                    .authorizationUri(provider.origin() + "/authorize")
                    .tokenUri(provider.origin() + "/token")
                    .jwkSetUri(provider.origin() + "/jwks")
                    .userNameAttributeName("sub")
                    .clientName("Test OIDC")
                    .build();
            return new InMemoryClientRegistrationRepository(google);
        }
    }

    static final class MockOidcProvider implements AutoCloseable {
        private final HttpServer server;
        private final RSAKey key = new RSAKeyGenerator(2048).keyID("test-key").generate();
        private final Map<String, String> tokens = new ConcurrentHashMap<>();

        MockOidcProvider() throws IOException, JOSEException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/jwks", request -> respond(request, 200, new JWKSet(key.toPublicJWK()).toString()));
            server.createContext("/token", request -> {
                String form = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String token = tokens.remove(formValue(form, "code"));
                if (token == null) {
                    respond(request, 400, "{\"error\":\"invalid_grant\"}");
                } else {
                    respond(request, 200, """
                            {"access_token":"test-access","token_type":"Bearer","expires_in":300,"id_token":"%s"}
                            """.formatted(token));
                }
            });
            server.start();
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String issueCode(String subject, String name, String nonce) throws JOSEException {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder().issuer(origin()).subject(subject).audience(CLIENT_ID)
                    .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                    .claim("nonce", nonce).claim("name", name).build();
            var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            token.sign(new RSASSASigner(key));
            String code = UUID.randomUUID().toString();
            tokens.put(code, token.serialize());
            return code;
        }

        @Override
        public void close() {
            server.stop(0);
        }

        private static void respond(HttpExchange exchange, int status, String json) throws IOException {
            byte[] data = json.getBytes(StandardCharsets.UTF_8);
            try (exchange) {
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, data.length);
                exchange.getResponseBody().write(data);
            }
        }
    }
}
