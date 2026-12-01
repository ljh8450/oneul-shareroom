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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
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

    @Test
    void createsOneTeamPerAccountAndKeyAndLimitsReadsToActiveMemberships() throws Exception {
        var leader = signIn("team-leader", "팀장");
        var member = signIn("team-member", "멤버");
        var outsider = signIn("team-outsider", "외부인");
        UUID leaderId = accountId(leader);
        UUID memberId = accountId(member);
        String key = UUID.randomUUID().toString();
        String csrf = csrfToken(leader);

        var created = leader.createTeam(key, csrf, "{\"name\":\" DB 스터디 \"}");
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var team = json.readTree(created.body());
        UUID teamId = UUID.fromString(team.get("id").asString());
        String path = "/api/teams/" + teamId;
        assertThat(team.get("name").asString()).isEqualTo("DB 스터디");
        assertThat(team.get("role").asString()).isEqualTo("LEADER");

        var replay = leader.createTeam(key, csrf, "{\"name\":\"DB 스터디\"}");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body())).isEqualTo(team);
        assertError(leader.createTeam(key, csrf, "{\"name\":\"다른 팀 이름\"}"), 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM memberships WHERE account_id = ? AND role = 'LEADER'",
                Long.class, leaderId)).isEqualTo(1);

        var separateAccount = outsider.createTeam(key, csrfToken(outsider), "{\"name\":\"별도 팀\"}");
        assertThat(separateAccount.statusCode()).isEqualTo(201);
        assertThat(json.readTree(separateAccount.body()).get("id").asString()).isNotEqualTo(teamId.toString());
        var outsiderList = outsider.get("/api/teams");
        assertThat(outsiderList.statusCode()).isEqualTo(200);
        assertThat(json.readTree(outsiderList.body()).get("items")).hasSize(1);
        assertError(outsider.get(path), 404, "NOT_FOUND");
        assertError(outsider.get("/api/teams/" + UUID.randomUUID()), 404, "NOT_FOUND");

        UUID membership = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO memberships (id, team_id, account_id, role, joined_at)
                VALUES (?, ?, ?, 'MEMBER', CURRENT_TIMESTAMP)
                """, membership, teamId, memberId);
        UUID invitation = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO invitations (id, team_id, created_by, token_digest, expires_at)
                VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP + INTERVAL '1 hour')
                """, invitation, teamId, leaderId, new byte[32]);

        var memberList = member.get("/api/teams");
        assertThat(memberList.statusCode()).isEqualTo(200);
        assertPrivateNoStore(memberList);
        var items = json.readTree(memberList.body()).get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("id").asString()).isEqualTo(teamId.toString());
        assertThat(items.get(0).get("role").asString()).isEqualTo("MEMBER");

        var memberDetail = member.get(path);
        assertThat(memberDetail.statusCode()).isEqualTo(200);
        assertPrivateNoStore(memberDetail);
        var detail = json.readTree(memberDetail.body());
        assertThat(detail.get("team")).isEqualTo(items.get(0));
        assertThat(detail.get("activeInvitationId").isNull()).isTrue();
        var members = detail.get("members");
        assertThat(members).hasSize(2);
        assertThat(members.get(0).get("accountId").asString()).isEqualTo(leaderId.toString());
        assertThat(members.get(1)).isEqualTo(json.valueToTree(Map.of("membershipId", membership.toString(),
                "accountId", memberId.toString(), "displayName", "멤버", "role", "MEMBER")));
        assertThat(json.readTree(leader.get(path).body()).get("activeInvitationId").asString())
                .isEqualTo(invitation.toString());

        jdbc.update("UPDATE memberships SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", membership);
        assertError(member.get(path), 404, "NOT_FOUND");
        assertThat(json.readTree(member.get("/api/teams").body()).get("items")).isEmpty();
        assertThat(json.readTree(leader.get(path).body()).get("members")).hasSize(1);
        jdbc.update("UPDATE invitations SET expires_at = CURRENT_TIMESTAMP WHERE id = ?", invitation);
        assertThat(json.readTree(leader.get(path).body()).get("activeInvitationId").isNull()).isTrue();
    }

    @Test
    void concurrentRetriesReturnTheSameTeam() throws Exception {
        var browser = signIn("concurrent-team", "동시 생성 테스트");
        UUID actor = accountId(browser);
        String key = UUID.randomUUID().toString();
        String csrf = csrfToken(browser);
        String body = "{\"name\":\"동시 생성 팀\"}";

        var first = browser.createTeamAsync(key, csrf, body);
        var second = browser.createTeamAsync(key, csrf, body);
        var firstResponse = first.join();
        var secondResponse = second.join();

        assertThat(new int[]{firstResponse.statusCode(), secondResponse.statusCode()})
                .containsExactlyInAnyOrder(201, 200);
        assertThat(json.readTree(firstResponse.body())).isEqualTo(json.readTree(secondResponse.body()));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM memberships WHERE account_id = ?", Long.class, actor))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE actor_id = ?", Long.class, actor))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM teams WHERE name = ?", Long.class, "동시 생성 팀"))
                .isEqualTo(1);
    }

    @Test
    void rollsBackTeamAndRequestKeyWhenLeaderMembershipCannotBeSaved() throws Exception {
        var browser = signIn("rollback-team", "롤백 테스트");
        UUID actor = accountId(browser);
        String key = UUID.randomUUID().toString();
        String csrf = csrfToken(browser);
        String teamName = "롤백 검증 팀";
        String body = json.writeValueAsString(Map.of("name", teamName));
        jdbc.execute("ALTER TABLE memberships ADD CONSTRAINT reject_test_leader CHECK (account_id <> '" + actor + "')");
        try {
            assertError(browser.createTeam(key, csrf, body), 500, "SERVER_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM teams WHERE name = ?", Long.class, teamName)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE actor_id = ?", Long.class, actor))
                    .isZero();
        } finally {
            jdbc.execute("ALTER TABLE memberships DROP CONSTRAINT reject_test_leader");
        }

        assertThat(browser.createTeam(key, csrf, body).statusCode()).isEqualTo(201);
    }

    @Test
    void teamApiValidatesInputAndRequiresSessionAndCsrf() throws Exception {
        var anonymous = new Browser();
        String key = UUID.randomUUID().toString();
        String valid = "{\"name\":\"입력 확인\"}";
        assertError(anonymous.get("/api/teams"), 401, "AUTH_REQUIRED");
        assertError(anonymous.createTeam(key, null, valid), 401, "AUTH_REQUIRED");

        var browser = signIn("team-validation", "팀 입력 검증");
        String csrf = csrfToken(browser);
        assertError(browser.createTeam(key, null, valid), 403, "CSRF_INVALID");
        assertError(browser.createTeam(key, "wrong-token", valid), 403, "CSRF_INVALID");
        assertError(browser.createTeam(null, csrf, valid), 400, "VALIDATION_FAILED");
        assertError(browser.createTeam("1-2-3-4-5", csrf, valid), 400, "VALIDATION_FAILED");
        assertError(browser.get("/api/teams/1-2-3-4-5"), 400, "VALIDATION_FAILED");
        for (String invalid : new String[]{"{", "null", "{}", "{\"name\":1}", "{\"name\":\"  \"}",
                "{\"name\":\"팀\",\"role\":\"LEADER\"}", json.writeValueAsString(Map.of("name", "🎉".repeat(81)))}) {
            assertError(browser.createTeam(key, csrf, invalid), 400, "VALIDATION_FAILED");
        }
        String eightyCharacters = json.writeValueAsString(Map.of("name", "🎉".repeat(80)));
        assertThat(browser.createTeam(key, csrf, eightyCharacters).statusCode()).isEqualTo(201);
    }

    private UUID accountId(Browser browser) throws Exception {
        var response = browser.get("/api/me");
        assertThat(response.statusCode()).isEqualTo(200);
        return UUID.fromString(json.readTree(response.body()).get("id").asString());
    }

    private String csrfToken(Browser browser) throws Exception {
        var response = browser.get("/api/csrf");
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("token").asString();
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

        HttpResponse<String> createTeam(String key, String csrfToken, String body) throws Exception {
            return client.send(teamRequest(key, csrfToken, body), HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> createTeamAsync(String key, String csrfToken, String body) {
            return client.sendAsync(teamRequest(key, csrfToken, body), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest teamRequest(String key, String csrfToken, String body) {
            var request = HttpRequest.newBuilder(app("/api/teams"))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            if (csrfToken != null) {
                request.header("X-CSRF-TOKEN", csrfToken);
            }
            return request.build();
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
