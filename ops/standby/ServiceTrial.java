// Compile only alongside the trusted backend bootJar, never package in the application.
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.oneul.shareroom.ShareroomApplication;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.support.BeanDefinitionRegistry;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.config.TaskManagementConfigUtils;
import org.springframework.security.oauth2.client.registration.*;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.UUID.randomUUID;

public final class ServiceTrial {
    private static final String HOST = "127.0.0.1";
    private static final String GATE = randomUUID().toString();
    private static final String SUBJECT = randomUUID().toString();
    private static final String MAIL = SUBJECT + "@example.invalid";
    private static final String TASKS = "/api/planner/tasks";
    private static final String TITLE = "Recovery " + randomUUID();
    private static final String BODY = """
            {"title":"%s","memo":null,"plannedDate":null,"dueAt":null}
            """.formatted(TITLE);
    private static final String REQUEST = randomUUID().toString();
    private static final String ROLE = "sr_service_trial";
    private static final String NONCE = System.getenv("TRIAL_CLUSTER");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Map<String, String> CODES = new ConcurrentHashMap<>();
    private static String issuer;
    private static String jdbcUrl;

    private static void check(boolean result) {
        if (!result) throw new IllegalStateException("Service trial check failed");
    }

    private static String parameter(String form, String key) {
        return Arrays.stream(form.split("&")).filter(s -> s.startsWith(key + "="))
                .map(s -> URLDecoder.decode(s.substring(key.length() + 1), UTF_8))
                .findFirst().orElseThrow();
    }

    private static void reply(HttpExchange exchange, int status, String result) throws IOException {
        try (exchange) {
            byte[] bytes = result.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class Lab {
        @Bean
        ClientRegistrationRepository registrations() {
            return new InMemoryClientRegistrationRepository(ClientRegistration.withRegistrationId("google")
                    .clientId("trial").clientSecret(randomUUID().toString())
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .redirectUri("{baseUrl}/login/oauth2/code/{registrationId}")
                    .scope("openid", "profile", "email").issuerUri(issuer)
                    .authorizationUri(issuer + "/authorize").tokenUri(issuer + "/token")
                    .jwkSetUri(issuer + "/jwks").userNameAttributeName("sub").clientName("Lab").build());
        }

        // Reject other local clients before any JDBC session or application filter.
        @Bean
        FilterRegistrationBean<Filter> trialGate() {
            var gate = new FilterRegistrationBean<Filter>();
            gate.setOrder(Integer.MIN_VALUE);
            gate.setFilter((request, response, chain) -> {
                if (GATE.equals(((HttpServletRequest) request).getHeader("X-Trial"))) {
                    chain.doFilter(request, response);
                } else {
                    ((HttpServletResponse) response).setStatus(404);
                }
            });
            return gate;
        }
    }

    private static ConfigurableApplicationContext launch() {
        String processor = TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME;
        var app = new SpringApplicationBuilder(ShareroomApplication.class, Lab.class)
                .initializers(context -> context.addBeanFactoryPostProcessor(factory -> {
                    var registry = (BeanDefinitionRegistry) factory;
                    if (registry.containsBeanDefinition(processor)) registry.removeBeanDefinition(processor);
                })).run("--spring.profiles.active=pilot", "--google.client.id=false",
                        "--SHAREROOM_PILOT_ALLOWED_EMAILS=" + MAIL,
                        "--spring.config.location=classpath:/application.properties,classpath:/application-pilot.properties",
                        "--server.address=" + HOST, "--server.port=0", "--spring.flyway.enabled=false",
                        "--spring.datasource.url=" + jdbcUrl, "--spring.datasource.username=" + ROLE,
                        "--spring.datasource.hikari.maximum-pool-size=3", "--spring.session.jdbc.cleanup-cron=-",
                        "--shareroom.push.worker.enabled=false", "--shareroom.notices.scheduler.enabled=false",
                        "--shareroom.ai.worker.enabled=false", "--shareroom.ai.base-url=http://127.0.0.1:1",
                        "--shareroom.incident.environment=LOCAL", "--logging.level.root=OFF",
                        "--spring.main.banner-mode=off");
        for (String bean : List.of(processor, "aiWorker", "noticeSchedule", "pushDispatcher", "routineReminderWorker"))
            check(!app.containsBean(bean));
        return app;
    }

    private static URI origin(ConfigurableApplicationContext app) {
        int port = ((WebServerApplicationContext) app).getWebServer().getPort();
        return URI.create("http://" + HOST + ":" + port);
    }

    private static String cookie(HttpResponse<String> response) {
        return response.headers().allValues("Set-Cookie").stream().filter(s -> s.startsWith("SESSION="))
                .map(s -> s.split(";", 2)[0]).findFirst().orElseThrow();
    }

    private static HttpRequest.Builder request(URI origin, String path) {
        return HttpRequest.newBuilder(origin.resolve(path)).header("X-Trial", GATE).timeout(Duration.ofSeconds(10));
    }

    private static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, int expected)
            throws Exception {
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        check(response.statusCode() == expected);
        return response;
    }

    private static JsonNode get(HttpClient client, URI base, String cookie, String path) throws Exception {
        return JSON.readTree(send(client, request(base, path).header("Cookie", cookie), 200).body());
    }

    private static JsonNode write(HttpClient client, URI base, String cookie, int expected) throws Exception {
        var post = request(base, TASKS).header("Cookie", cookie).header("Idempotency-Key", REQUEST)
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(BODY));
        if (expected != 403)
            post.header("X-CSRF-TOKEN", get(client, base, cookie, "/api/csrf").path("token").asString());
        return JSON.readTree(send(client, post, expected).body());
    }

    private static void trial(HttpServer provider) throws Exception {
        issuer = "http://" + HOST + ":" + provider.getAddress().getPort();
        var key = new RSAKeyGenerator(2048).keyID("lab").generate();
        provider.createContext("/jwks", e -> reply(e, 200, new JWKSet(key.toPublicJWK()).toString()));
        provider.createContext("/token", e -> {
            String form = new String(e.getRequestBody().readNBytes(4096), UTF_8);
            String token = CODES.remove(parameter(form, "code"));
            if (token == null) reply(e, 400, "{}");
            else reply(e, 200, JSON.writeValueAsString(Map.of("token_type", "Bearer",
                    "access_token", randomUUID().toString(), "expires_in", 300, "id_token", token)));
        });
        provider.start();

        System.out.println("TRIAL BOOT");
        String session;
        UUID owner;
        JsonNode task;
        try (var app = launch(); var client = HttpClient.newHttpClient()) {
            URI base = origin(app);
            send(client, HttpRequest.newBuilder(base.resolve("/api/me")).timeout(Duration.ofSeconds(5)), 404);
            send(client, request(base, "/api/me"), 401);
            System.out.println("TRIAL LOGIN");
            var start = send(client, request(base, "/oauth2/authorization/google"), 302);
            var location = URI.create(start.headers().firstValue("Location").orElseThrow());
            check(location.toString().startsWith(issuer + "/authorize?"));
            String query = location.getRawQuery();
            Instant now = Instant.now();
            var claims = new JWTClaimsSet.Builder().issuer(issuer).subject(SUBJECT).audience("trial")
                    .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                    .claim("nonce", parameter(query, "nonce")).claim("name", "Recovery trial")
                    .claim("email", MAIL).claim("email_verified", true).build();
            var token = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
            token.sign(new RSASSASigner(key));
            String code = randomUUID().toString();
            CODES.put(code, token.serialize());
            var finish = send(client, request(base, "/login/oauth2/code/google?code=" + code +
                    "&state=" + URLEncoder.encode(parameter(query, "state"), UTF_8))
                    .header("Cookie", cookie(start)), 302);
            check(URI.create(finish.headers().firstValue("Location").orElseThrow()).getQuery() == null);
            session = cookie(finish);
            owner = UUID.fromString(get(client, base, session, "/api/me").path("id").asString());
            System.out.println("TRIAL WRITE");
            write(client, base, session, 403);
            task = write(client, base, session, 201);
            check(TITLE.equals(task.path("title").asString()));
            System.out.println("TRIAL READ");
            check(task.equals(get(client, base, session, TASKS + "/" + UUID.fromString(task.path("id").asString()))));
            System.out.println("TRIAL MATCH");
        }
        System.out.println("TRIAL RESTART");
        try (var app = launch(); var client = HttpClient.newHttpClient()) {
            URI base = origin(app);
            System.out.println("TRIAL VERIFY");
            check(owner.toString().equals(get(client, base, session, "/api/me").path("id").asString()));
            check(task.equals(get(client, base, session, TASKS + "/" + UUID.fromString(task.path("id").asString()))));
            check(task.equals(write(client, base, session, 200)));
            check(app.getBean(JdbcTemplate.class).queryForObject(
                    "SELECT count(*) FROM personal_tasks WHERE owner_id=? AND title=?", Long.class, owner, TITLE) == 1L);
        }
        System.out.println("TRIAL DONE");
    }

    public static void main(String[] args) throws Exception {
        check(NONCE.matches("sr_lab_[0-9a-f]{24}"));
        int port = Integer.parseInt(System.getenv("TRIAL_PORT"));
        check(port > 0 && port <= 65535);
        jdbcUrl = "jdbc:postgresql://" + HOST + ":" + port +
                "/sr_replay?currentSchema=shareroom_pilot&sslmode=disable&connectTimeout=5";
        try (var db = DriverManager.getConnection(jdbcUrl, ROLE, System.getenv("SPRING_DATASOURCE_PASSWORD"));
             var st = db.createStatement();
             var row = st.executeQuery("""
                 SELECT current_setting('cluster_name'), current_database()='sr_replay'
                   AND current_user='sr_service_trial' AND inet_server_addr()=inet '127.0.0.1'
                   AND row_security_active('accounts') AND row_security_active('spring_session')
                   AND NOT EXISTS (TABLE accounts) AND NOT EXISTS (TABLE spring_session)
                 """)) {
            check(row.next() && NONCE.equals(row.getString(1)) && row.getBoolean(2));
        }
        ProxySelector.setDefault(new ProxySelector() {
            public List<Proxy> select(URI uri) {
                check(HOST.equals(uri.getHost()));
                return List.of(Proxy.NO_PROXY);
            }
            public void connectFailed(URI uri, SocketAddress address, IOException error) {}
        });
        var provider = HttpServer.create(new InetSocketAddress(HOST, 0), 0);
        try {
            trial(provider);
        } finally {
            provider.stop(0);
        }
    }
}
