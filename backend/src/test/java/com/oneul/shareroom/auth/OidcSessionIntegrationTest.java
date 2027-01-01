package com.oneul.shareroom.auth;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipInputStream;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.oneul.shareroom.meeting.infrastructure.RevokedFileCleanup;
import com.oneul.shareroom.notice.application.Notices;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"google.client.id=false", "spring.session.jdbc.cleanup-cron=-", "shareroom.notices.scheduler.enabled=false",
                "shareroom.files.cleanup.enabled=false",
                "spring.datasource.hikari.maximum-pool-size=4",
                "SHAREROOM_PUBLIC_ORIGIN=http://localhost:5174", "google.client.secret=test-fixture",
                "SHAREROOM_CALENDAR_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
                "SHAREROOM_VAPID_PUBLIC_KEY=" + OidcSessionIntegrationTest.VAPID_PUBLIC_KEY})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class OidcSessionIntegrationTest {
    private static final String CLIENT_ID = "test-client";
    private static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");
    static final String VAPID_PUBLIC_KEY =
            "BP4z9KsN6nGRTbVYI_c7VJSPQTBtkgcy27mlmlMoZIIgDll6e3vCYLocInmYWAmS6TlzAC8wEqKK6PBru3jl7A8";
    private static final String PUSH_PUBLIC_KEY =
            "BCVxsr7N_eNgVRqvHtD0zTZsEc6-VV-JvLexhqUzORcxaOzi6-AYWXvTBHm4bjyPjs7Vd8pZGH6SRpkNtoIAiw4";
    private static final String PUSH_AUTH = "BTBZMqHH6r4Tts7J_aSIgg";
    private static final String PUSH_SUBSCRIPTIONS = "/api/push/subscriptions";
    private static final String REMINDER_ON = "{\"enabled\":true}";
    private static final String REMINDER_OFF = "{\"enabled\":false}";
    private static final String UNSCHEDULED_MEETING = """
            {"title":"첫 회차","startsAt":null,"callUrl":null,"preparations":[]}
            """;
    private static final String TEMPLATE_MATERIAL = """
            {"title":"지난 발표 양식","kind":"TEMPLATE","url":"https://example.org/study-template?view=original#page"}
            """;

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

    @Autowired
    private RevokedFileCleanup revokedFileCleanup;

    @Autowired
    private Notices notices;

    @Autowired
    private com.oneul.shareroom.notice.application.TeamNoticeAutomation teamNotices;

    @MockitoBean
    private Clock clock;

    @BeforeEach
    void useCurrentTime() {
        when(clock.instant()).thenAnswer(invocation -> Instant.now());
    }

    private ObjectNode billingEvent(String type, UUID team, UUID order, long until) {
        var event = json.createObjectNode().put("id", "evt_" + UUID.randomUUID()).put("type", type)
                .put("api_version", "2024-06-20").put("livemode", false).put("created", Instant.now().getEpochSecond());
        var obj = event.putObject("data").putObject("object").put("customer", "cus_" + order);
        boolean invoice = type.startsWith("invoice.");
        var metadata = (invoice ? obj.putObject("subscription_details") : obj).putObject("metadata");
        metadata.put("team", team.toString()).put("order", order.toString()).put("plan", "TEAM_MONTHLY");
        var line = obj.putObject(invoice ? "lines" : "items").putArray("data").addObject().put("quantity", 1);
        line.putObject("price").put("id", "price_fixture").put("currency", "krw").put("unit_amount", 14900)
                .putObject("recurring").put("interval", "month").put("interval_count", 1);
        if (invoice) {
            boolean paid = type.equals("invoice.paid");
            obj.put("id", "in_" + order + until).put("subscription", "sub_" + order).put("currency", "krw")
                    .put("status", paid ? "paid" : "open").put("amount_due", 14900).put("amount_paid", paid ? 14900 : 0)
                    .put("amount_remaining", paid ? 0 : 14900);
            line.put("amount", 14900).put("subscription", "sub_" + order).put("type", "subscription")
                    .putObject("period").put("start", until - 2592000).put("end", until);
        } else obj.put("id", "sub_" + order).put("status", "canceled");
        return event;
    }

    private HttpRequest signedBilling(JsonNode event, String secret) throws Exception {
        String body = event.toString(), time = Long.toString(Instant.now().getEpochSecond());
        var mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        var signature = java.util.HexFormat.of().formatHex(mac.doFinal((time + "." + body).getBytes(StandardCharsets.UTF_8)));
        return HttpRequest.newBuilder(app("/api/billing/events")).header("Content-Type", "application/json")
                .header("Stripe-Signature", "t=" + time + ",v1=" + signature).POST(HttpRequest.BodyPublishers.ofString(body)).build();
    }

    @Test
    void subscriptionBindsTeamAndPriceAndRetriesAtomicEntitlements() throws Exception {
        var leader = signIn("billing_leader","구독 팀장");
        var member = signIn("billing_member","일반 멤버");
        String csrf = csrfToken(leader), teamPath = createTeamPath(leader,csrf);
        UUID team = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        String base = teamPath + "/billing", key = UUID.randomUUID().toString(), plan = "{\"planKey\":\"TEAM_MONTHLY\"}";
        var invite = issue(leader,teamPath + "/invitations",csrf);
        member.acceptInvitation(invite.token(),csrfToken(member));
        assertThat(member.get(base).statusCode()).isEqualTo(403);
        assertThat(member.postWithKey(base + "/checkout",key,csrfToken(member),plan).statusCode()).isEqualTo(403);
        assertThat(leader.postWithKey(base + "/checkout",key,null,plan).statusCode()).isEqualTo(403);
        assertThat(leader.postWithKey(base + "/checkout",key,csrf,"{\"planKey\":\"UNKNOWN\"}").statusCode()).isEqualTo(400);
        var started = leader.postWithKey(base + "/checkout",key,csrf,plan);
        assertThat(started.statusCode()).as(started.body()).isEqualTo(201);
        assertThat(leader.postWithKey(base + "/checkout",key,csrf,plan).body()).isEqualTo(started.body());
        UUID order = dbOrderId(team);
        long until = Instant.now().plusSeconds(2592000).getEpochSecond();
        var paid = billingEvent("invoice.paid",team,order,until);
        var handler = HttpResponse.BodyHandlers.ofString();
        try (var http = HttpClient.newHttpClient()) {
            assertThat(http.send(signedBilling(paid,"incorrect"),handler).statusCode()).isEqualTo(401);
            // The sandbox account default can differ from the configured webhook snapshot version.
            var unpinned = paid.deepCopy().put("api_version", "2026-11-18.endive");
            assertThat(http.send(signedBilling(unpinned,"whsec_fixture"),handler).statusCode()).isEqualTo(400);
            var live = paid.deepCopy().put("livemode", true);
            assertThat(http.send(signedBilling(live,"whsec_fixture"),handler).statusCode()).isEqualTo(400);
            var wrong = paid.deepCopy();
            ((ObjectNode) wrong.at("/data/object")).put("amount_due",14901);
            assertThat(http.send(signedBilling(wrong,"whsec_fixture"),handler).statusCode()).isEqualTo(400);
            wrong = paid.deepCopy();
            ((ObjectNode) wrong.at("/data/object/subscription_details/metadata")).put("team",UUID.randomUUID().toString());
            assertThat(http.send(signedBilling(wrong,"whsec_fixture"),handler).statusCode()).isEqualTo(400);
            wrong = paid.deepCopy();
            ((ObjectNode) wrong.at("/data/object/lines/data/0/price")).put("id","price_other");
            assertThat(http.send(signedBilling(wrong,"whsec_fixture"),handler).statusCode()).isEqualTo(400);
            assertThat(json.readTree(leader.get(teamPath+"/entitlement").body()).path("plan").asString()).isEqualTo("PILOT");

            // Force a storage error after event insertion and verify that Stripe can redeliver the same ID.
            jdbc.execute("ALTER TABLE team_entitlement_changes ADD CONSTRAINT billing_retry_fixture CHECK(billing_event_id IS DISTINCT FROM '"
                    + paid.path("id").asString() + "')");
            try {
                assertThat(http.send(signedBilling(paid,"whsec_fixture"),handler).statusCode()).isEqualTo(500);
                assertThat(jdbc.queryForObject("SELECT count(*) FROM billing_events WHERE order_id=?",Integer.class,order)).isZero();
            } finally { jdbc.execute("ALTER TABLE team_entitlement_changes DROP CONSTRAINT billing_retry_fixture"); }
            var request = signedBilling(paid,"whsec_fixture");
            var first = http.sendAsync(request,handler);
            var second = http.sendAsync(request,handler);
            assertThat(first.join().statusCode()).isEqualTo(204);
            assertThat(second.join().statusCode()).isEqualTo(204);
            assertThat(json.readTree(leader.get(teamPath+"/entitlement").body()).path("plan").asString()).isEqualTo("PAID");
            var schedule = billingEvent("customer.subscription.updated",team,order,until);
            var changed = (ObjectNode) schedule.at("/data/object");
            changed.put("status","active").put("cancel_at",until);
            assertThat(http.send(signedBilling(schedule,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(json.readTree(leader.get(base).body()).path("cancelAt").isString()).isTrue();
            // A different snapshot in the same second must resolve to the provider's current schedule.
            changed.putNull("cancel_at");
            schedule.put("id","evt_"+UUID.randomUUID());
            assertThat(http.send(signedBilling(schedule,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(json.readTree(leader.get(base).body()).path("cancelAt").isNull()).isTrue();
            long renewal = until + 2592000;
            var failed = billingEvent("invoice.payment_failed",team,order,renewal);
            assertThat(http.send(signedBilling(failed,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            var state = json.readTree(leader.get(base).body());
            assertThat(state.path("status").asString()).isEqualTo("PAST_DUE");
            assertThat(Instant.parse(state.path("renewalAt").asString()).getEpochSecond()).isEqualTo(until);
            assertThat(leader.write(base+"/portal","POST",csrf,null).statusCode()).isEqualTo(200);
            assertThat(http.send(signedBilling(billingEvent("invoice.paid",team,order,renewal),"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            failed.put("id","evt_"+UUID.randomUUID());
            assertThat(http.send(signedBilling(failed,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(json.readTree(leader.get(base).body()).path("status").asString()).isEqualTo("ACTIVE");
            assertThat(http.send(signedBilling(billingEvent("customer.subscription.deleted",team,order,renewal),"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(http.send(signedBilling(billingEvent("invoice.paid",team,order,until),"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            state = json.readTree(leader.get(base).body());
            assertThat(state.path("status").asString()).isEqualTo("CANCELED");
            assertThat(state.path("history").size()).isEqualTo(8);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM team_entitlement_changes WHERE team_id=? AND billing_event_id IS NOT NULL",
                    Integer.class,team)).isEqualTo(2);
            assertThat(Instant.parse(json.readTree(leader.get(teamPath+"/entitlement").body()).path("validUntil").asString())
                    .getEpochSecond()).isEqualTo(renewal);
        }
    }

    @Test
    void expiredCheckoutCanRestartAndDelayedApprovalCannotReopenCanceledSubscription() throws Exception {
        var leader = signIn("billing-restart","재시도 팀장");
        String csrf = csrfToken(leader), teamPath = createTeamPath(leader,csrf);
        UUID team = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        String checkout = teamPath + "/billing/checkout", plan = "{\"planKey\":\"TEAM_MONTHLY\"}";
        String firstKey = UUID.randomUUID().toString();
        assertThat(leader.postWithKey(checkout,firstKey,csrf,plan).statusCode()).isEqualTo(201);
        UUID order = dbOrderId(team);
        var expired = billingEvent("customer.subscription.deleted",team,order,0);
        expired.put("type","checkout.session.expired");
        ((ObjectNode) expired.at("/data/object")).put("id","cs_test_"+order).put("status","expired");
        try (var http = HttpClient.newHttpClient()) {
            var handler = HttpResponse.BodyHandlers.ofString();
            assertThat(http.send(signedBilling(expired,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(leader.postWithKey(checkout,firstKey,csrf,plan).statusCode()).isEqualTo(409);
            assertThat(leader.postWithKey(checkout,UUID.randomUUID().toString(),csrf,plan).statusCode()).isEqualTo(201);
            UUID next = jdbc.queryForObject("SELECT id FROM billing_orders WHERE team_id=? AND status='PENDING'",UUID.class,team);
            long ended = Instant.now().minusSeconds(120).getEpochSecond();
            var canceled = billingEvent("customer.subscription.deleted",team,next,ended);
            var paid = billingEvent("invoice.paid",team,next,ended);
            paid.put("created",ended);
            assertThat(http.send(signedBilling(canceled,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            assertThat(http.send(signedBilling(paid,"whsec_fixture"),handler).statusCode()).isEqualTo(204);
            var state = json.readTree(leader.get(teamPath + "/billing").body());
            assertThat(state.path("status").asString()).isEqualTo("CANCELED");
            var entitlement = json.readTree(leader.get(teamPath + "/entitlement").body());
            assertThat(entitlement.path("configuredPlan").asString()).isEqualTo("PAID");
            assertThat(entitlement.path("plan").asString()).isEqualTo("FREE");
            assertThat(entitlement.path("searchEnabled").asBoolean()).isFalse();
        }
    }

    private UUID dbOrderId(UUID team) {
        return jdbc.queryForObject("SELECT id FROM billing_orders WHERE team_id=?",UUID.class,team);
    }

    private JsonNode aiReady(Browser browser,String job) throws Exception {
        for(int i=0;i<150;i++) {
            var response=browser.get(job);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            var value=json.readTree(response.body());
            if(!List.of("PENDING","RUNNING").contains(value.path("status").asString())) return value;
            Thread.sleep(100);
        }
        throw new AssertionError("AI worker did not finish "+job);
    }
    private String aiStart(Browser actor,String csrf,ObjectNode body) throws Exception {
        var response=actor.postWithKey("/api/ai/jobs",UUID.randomUUID().toString(),csrf,body.toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(202);
        return "/api/ai/jobs/"+json.readTree(response.body()).path("id").asString();
    }
    private ObjectNode choose(JsonNode proposal) {
        var selected=json.createObjectNode();
        var item=selected.putArray("items").addObject();
        item.put("confirmed",true);item.set("changeId",proposal.get("id"));item.set("expectedVersion",proposal.get("expectedVersion"));item.set("editedValue",proposal.get("after"));
        return selected;
    }

    // Seed finished reviews only. These tests do not enqueue work or consume the shared daily call budget.
    private JsonNode readReview(Browser actor, String job) throws Exception {
        var response = actor.get(job);
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        return json.readTree(response.body());
    }

    @Test
    void aiReviewReadPreservesOriginalAcrossCurrentApplyUndoAndReplays() throws Exception {
        var actor = signIn("review-read-owner", "초안 작성자");
        var outsider = signIn("review-read-other", "다른 사용자");
        String csrf = csrfToken(actor), other = csrfToken(outsider);
        UUID owner = accountId(actor), task = UUID.randomUUID(), id = UUID.randomUUID(), change = UUID.randomUUID();
        String job = "/api/ai/jobs/" + id, applications = job + "/applications";
        jdbc.update("INSERT INTO personal_tasks(id,owner_id,title,created_at) VALUES (?,?,'원래 제목',now())", task, owner);
        var target = json.createObjectNode().put("id", task.toString()).put("resource", "TASK")
                .put("version", 1).put("title", "원래 제목");
        var input = json.createObjectNode().put("audio", "data:audio/webm;base64," + "AQID".repeat(4096));
        input.set("target", target);
        input.putArray("sources");
        var result = json.createObjectNode();
        var proposal = result.putArray("proposals").addObject().put("id", change.toString()).put("resource", "TASK")
                .put("action", "UPDATE").put("expectedVersion", 1);
        proposal.set("before", target);
        proposal.putObject("after").put("title", "검토한 제목");
        proposal.putArray("needsConfirmation");
        jdbc.update("""
                INSERT INTO ai_jobs(id,owner_id,kind,input,result,status)
                VALUES (?,?,'PERSONAL_AUDIO',?::jsonb,?::jsonb,'REVIEW')
                """, id, owner, input.toString(), result.toString());

        assertThat(readReview(actor, job).path("applications")).isEmpty();
        assertThat(readReview(actor, job + "/current").path("title").asString()).isEqualTo("원래 제목");
        assertThat(readReview(actor, job).path("input")).isEqualTo(input);
        String key = UUID.randomUUID().toString(), body = choose(proposal).toString();
        assertError(outsider.get(job + "/current"), 404, "NOT_FOUND");
        assertError(outsider.write(job + "/input", "DELETE", other, null), 404, "NOT_FOUND");
        assertError(outsider.postWithKey(applications, key, other, body), 404, "NOT_FOUND");

        var applied = actor.postWithKey(applications, key, csrf, body);
        assertThat(applied.statusCode()).isEqualTo(201);
        var receipt = json.readTree(applied.body());
        assertThat(receipt.path("changedResourceIds").get(0).asString()).isEqualTo(task.toString());
        assertThat(receipt.path("appliedChangeIds").get(0).asString()).isEqualTo(change.toString());
        var replay = actor.postWithKey(applications, key, csrf, body);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body())).isEqualTo(receipt);
        assertThat(readReview(actor, job + "/current").path("title").asString()).isEqualTo("검토한 제목");
        var after = readReview(actor, job);
        assertThat(after.path("input")).isEqualTo(input);
        assertThat(after.path("applications")).hasSize(1);
        assertThat(after.path("applications").get(0)).isEqualTo(receipt);

        String undo = applications + "/" + receipt.path("id").asString() + "/undo";
        String undoKey = UUID.randomUUID().toString();
        assertError(outsider.postWithKey(undo, undoKey, other, null), 404, "NOT_FOUND");
        var undone = actor.postWithKey(undo, undoKey, csrf, null);
        assertThat(undone.statusCode()).isEqualTo(200);
        var restored = json.readTree(undone.body());
        assertThat(restored.hasNonNull("undoneAt")).isTrue();
        var repeatUndo = actor.postWithKey(undo, undoKey, csrf, null);
        assertThat(repeatUndo.statusCode()).isEqualTo(200);
        assertThat(json.readTree(repeatUndo.body())).isEqualTo(restored);
        assertThat(readReview(actor, job + "/current").path("title").asString()).isEqualTo("원래 제목");
        var finalReview = readReview(actor, job);
        assertThat(finalReview.path("input")).isEqualTo(input);
        assertThat(finalReview.path("applications")).hasSize(1);
        assertThat(finalReview.path("applications").get(0)).isEqualTo(restored);

        assertThat(actor.write(job + "/result", "DELETE", csrf, null).statusCode()).isEqualTo(204);
        var cleared = readReview(actor, job);
        assertThat(cleared.path("input")).isEqualTo(input);
        assertThat(cleared.path("result").isNull()).isTrue();
        assertThat(actor.write(job + "/input", "DELETE", csrf, null).statusCode()).isEqualTo(204);
    }

    @Test
    void aiReviewReadOrdersApplicationTiesKeepsDuplicateResourcesAndEmptyHistoryRows() throws Exception {
        var actor = signIn("review-read-order", "적용 이력");
        UUID owner = accountId(actor), id = UUID.randomUUID();
        String job = "/api/ai/jobs/" + id;
        long prefix = id.getMostSignificantBits();
        UUID first = new UUID(prefix, 3), second = new UUID(prefix, 1), third = new UUID(prefix, 2);
        UUID low = new UUID(prefix, 4), high = new UUID(prefix, 5);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), d = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO ai_jobs(id,owner_id,kind,input,result,status)
                VALUES (?,?,'INK_OR_SKETCH','{"image":"demo","photo":"photo","ink":"[]"}','{}','REVIEW')
                """, id, owner);
        try {
            // The oldest application sorts first despite having the highest ID. The other two tie exactly.
            jdbc.update("""
                    INSERT INTO ai_applications(id,job_id,applied_at,undone_at) VALUES
                    (?,?,now(),NULL), (?,?,now()-interval '1 second',now()), (?,?,now(),NULL)
                    """, third, id, first, id, second, id);
            jdbc.update("""
                    INSERT INTO ai_applied_changes(job_id,change_id,application_id,resource,resource_id,after_version,previous)
                    VALUES (?, ?, ?, 'TASK', ?, 1, 'null'), (?, ?, ?, 'TASK', ?, 2, 'null'),
                           (?, ?, ?, 'TASK', ?, 3, 'null'), (?, ?, ?, 'TASK', ?, 4, 'null')
                    """, id, a, second, high, id, b, second, low, id, c, second, high, id, d, third, high);
            var rows = readReview(actor, job).path("applications");
            assertThat(rows.valueStream().map(row -> row.path("id").asString()).toList())
                    .containsExactly(first.toString(), second.toString(), third.toString());
            assertThat(rows.get(0).hasNonNull("undoneAt")).isTrue();
            assertThat(rows.get(0).path("changedResourceIds")).isEmpty();
            assertThat(rows.get(0).path("appliedChangeIds")).isEmpty();
            assertThat(rows.get(1).path("undoneAt").isNull()).isTrue();
            assertThat(rows.get(1).path("changedResourceIds").valueStream().map(v -> v.asString()).toList())
                    .containsExactly(low.toString(), high.toString(), high.toString());
            assertThat(rows.get(1).path("appliedChangeIds").valueStream().map(v -> v.asString()).toList())
                    .containsExactlyInAnyOrder(a.toString(), b.toString(), c.toString());
            assertThat(rows.get(2).path("appliedChangeIds").valueStream().map(v -> v.asString()).toList())
                    .containsExactly(d.toString());

            String csrf = csrfToken(actor);
            assertThat(actor.write(job + "/input", "DELETE", csrf, null).statusCode()).isEqualTo(204);
            var retained = readReview(actor, job);
            assertThat(retained.path("input")).isEqualTo(json.createObjectNode().put("deleted", true));
            assertThat(retained.path("applications")).isEqualTo(rows);
            assertThat(retained.path("result").isObject()).isTrue();
            assertThat(readReview(actor, job + "/status").path("inputDeleted").asBoolean()).isTrue();
        } finally {
            // Discard the intentionally artificial empty and repeated change records with their parent.
            jdbc.update("DELETE FROM ai_jobs WHERE id=? AND owner_id=?", id, owner);
        }
    }

    @Test
    void aiReviewReadKeepsConsentFenceAfterOriginalDeletionAndRejectsChangedRoster() throws Exception {
        var room = new RecordingRoom("ai-review");
        UUID id = UUID.randomUUID();
        String job = "/api/ai/jobs/" + id;
        var input = json.createObjectNode().put("audio", "data:audio/webm;base64,AQID")
                .put("recordingEpoch", room.epoch).put("minutesVersion", 1);
        jdbc.update("""
                INSERT INTO ai_jobs(id,owner_id,team_id,meeting_id,member_id,kind,input,result,status)
                VALUES (?,?,?,?,?,'MEETING_TRANSCRIPT',?::jsonb,'{"proposals":[]}','REVIEW')
                """, id, room.owner, pathId(room.team), pathId(room.meeting),
                UUID.fromString(ownMembershipId(room.leader, room.team)), input.toString());
        try {
            assertError(room.member.get(job + "/current"), 404, "NOT_FOUND");
            assertThat(readReview(room.leader, job + "/current").path("version").asInt()).isOne();
            assertThat(readReview(room.leader, job).path("input")).isEqualTo(input);
            assertThat(room.leader.write(job + "/input", "DELETE", room.csrf, null).statusCode()).isEqualTo(204);
            var retained = readReview(room.leader, job);
            assertThat(retained.path("input").has("audio")).isFalse();
            assertThat(retained.path("input").path("recordingEpoch").asString()).isEqualTo(room.epoch);
            assertThat(retained.path("input").path("minutesVersion").asInt()).isOne();
            assertThat(retained.path("result").isObject()).isTrue();
            assertError(room.leader.write(job + "/retry", "POST", room.csrf, "{}"), 409, "VERSION_CONFLICT");

            // Change just the epoch first to exercise authorization independently of the V25 purge trigger.
            assertThat(jdbc.update("UPDATE ai_team_roster_epochs SET epoch=epoch+1 WHERE team_id=?",
                    pathId(room.team))).isOne();
            assertThat(room.readyEpoch(room.leader)).isNotEqualTo(room.epoch);
            assertError(room.leader.get(job), 403, "FORBIDDEN");
            assertError(room.leader.get(job + "/current"), 403, "FORBIDDEN");
            assertError(room.leader.postWithKey(job + "/applications", UUID.randomUUID().toString(),
                    room.csrf, "{\"items\":[]}"), 403, "FORBIDDEN");

            // A real roster change also cancels the review. Later agreement cannot restore it.
            var newcomer = signIn("review-read-newcomer", "새 참가자");
            String csrf = csrfToken(newcomer);
            var link = issue(room.leader, room.team + "/invitations", room.csrf);
            assertThat(newcomer.acceptInvitation(link.token(), csrf).statusCode()).isEqualTo(200);
            room.agree(newcomer, csrf, true);
            assertThat(room.readyEpoch(room.leader)).isNotEqualTo(room.epoch);
            var canceled = readReview(room.leader, job);
            assertThat(canceled.path("status").asString()).isEqualTo("CANCELED");
            assertThat(canceled.path("input").isNull()).isTrue();
            assertThat(canceled.path("result").isNull()).isTrue();
        } finally {
            jdbc.update("DELETE FROM ai_jobs WHERE id=? AND owner_id=?", id, room.owner);
        }
    }

    @Test
    void aiFieldAssistanceRequiresConsentAndReturnsDraftsOnly() throws Exception {
        var actor = signIn("field-helper","입력 도움");
        String csrf = csrfToken(actor);
        var input = json.createObjectNode().put("kind","PERSONAL_PLAN").put("fieldAssist","datetime-local")
                .put("text","다음 모임 시각").put("externalConsent",false);
        assertThat(actor.postWithKey("/api/ai/jobs",UUID.randomUUID().toString(),csrf,input.toString()).statusCode()).isEqualTo(403);
        var result = aiReady(actor,aiStart(actor,csrf,input.put("externalConsent",true))).path("result");
        assertThat(result.path("fieldSuggestion").asString()).isEqualTo("2030-12-21T13:00");
        assertThat(result.path("proposals").size()).isZero();
        var speech = aiReady(actor,aiStart(actor,csrf,input.put("kind","PERSONAL_AUDIO").put("fieldAssist","text")
                .put("audio","data:audio/webm;base64,AQID"))).path("result");
        assertThat(speech.path("transcriptText").asString()).isEqualTo("음성 원문 검증");
        assertThat(speech.path("fieldSuggestion").asString()).isEqualTo("검토한 문장");
    }

    @Test
    void aiPersonalReviewReplaysSelectionPreservesDeadlineAndProtectsLaterEdits() throws Exception {
        var actor=signIn("ai-personal","초안 작성자");var outsider=signIn("ai-other","다른 계정");String csrf=csrfToken(actor);
        var input=json.createObjectNode().put("kind","PERSONAL_PLAN").put("text","전체유형").put("externalConsent",true);
        String job=aiStart(actor,csrf,input);
        assertThat(outsider.get(job).statusCode()).isEqualTo(404);
        var ready=aiReady(actor,job);assertThat(ready.path("status").asString()).as(ready.toString()).isEqualTo("REVIEW");
        var proposals=ready.path("result").path("proposals");
        assertThat(proposals.size()).isEqualTo(4);
        var selection=choose(proposals.get(0));
        ((ObjectNode)selection.path("items").get(0).path("editedValue")).put("dueAt","2030-01-10T00:00:00Z");
        String key=UUID.randomUUID().toString();
        var response=actor.postWithKey(job+"/applications",key,csrf,selection.toString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        var application=json.readTree(response.body());
        String task=application.path("changedResourceIds").get(0).asString();
        var replay=actor.postWithKey(job+"/applications",key,csrf,selection.toString());
        assertThat(replay.statusCode()).isEqualTo(200);assertThat(json.readTree(replay.body())).isEqualTo(application);
        String targetJob=aiStart(actor,csrf,input.put("targetId",task).put("targetResource","TASK"));
        var change=aiReady(actor,targetJob).path("result").path("proposals").get(0);
        assertThat(change.path("before").path("dueAt").asString()).isEqualTo("2030-01-10T00:00:00Z");
        assertThat(change.path("after").path("dueAt").asString()).isEqualTo("2030-01-10T00:00:00Z");
        jdbc.update("UPDATE personal_tasks SET title='다른 화면의 편집',version=version+1 WHERE id=?",UUID.fromString(task));
        assertError(actor.postWithKey(targetJob+"/applications",UUID.randomUUID().toString(),csrf,choose(change).toString()),409,"VERSION_CONFLICT");
        assertError(actor.postWithKey(job+"/applications/"+application.path("id").asString()+"/undo",UUID.randomUUID().toString(),csrf,null),409,"VERSION_CONFLICT");
        var latest=json.readTree(actor.get(targetJob+"/current").body());
        assertThat(latest.path("title").asString()).isEqualTo("다른 화면의 편집");
        assertThat(actor.write(targetJob+"/retry","POST",csrf,"{\"refreshTarget\":true}").statusCode()).isEqualTo(202);
        var revised=aiReady(actor,targetJob).path("result").path("proposals").get(0);
        assertThat(revised.path("expectedVersion").asInt()).isEqualTo(latest.path("version").asInt());
        for(int i=1;i<4;i++) {
            var created=actor.postWithKey(job+"/applications",UUID.randomUUID().toString(),csrf,choose(proposals.get(i)).toString());
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            var undo=actor.postWithKey(job+"/applications/"+json.readTree(created.body()).path("id").asString()+"/undo",UUID.randomUUID().toString(),csrf,null);
            assertThat(undo.statusCode()).as(undo.body()).isEqualTo(200);
        }
        assertThat(actor.write(job+"/result","DELETE",csrf,null).statusCode()).isEqualTo(204);
        var deleted=json.readTree(actor.get(job).body());
        assertThat(deleted.path("result").isNull()).isTrue();assertThat(deleted.path("input").path("text").asString()).isEqualTo("전체유형");
    }

    private static final String RECORDING_ORIGIN = "http://localhost:5174";

    private final class RecordingRoom {
        final String subject;
        final Browser leader;
        final Browser member;
        final UUID owner;
        final String csrf;
        final String memberCsrf;
        final String team;
        final String meeting;
        final String consent;
        final String watch;
        final String epoch;

        RecordingRoom(String tag) throws Exception {
            subject = "watch-" + tag;
            leader = signIn(subject, "녹음 팀장");
            member = signIn(subject + "-member", "녹음 참가자");
            owner = accountId(leader);
            csrf = csrfToken(leader);
            memberCsrf = csrfToken(member);
            team = createTeamPath(leader, csrf);
            join();
            meeting = createMeetingPath(leader, csrf, team, UNSCHEDULED_MEETING);
            consent = meeting + "/recording-consent/me";
            watch = consent + "/watch";
            assertThat(agree(leader, csrf, true).path("ready").asBoolean()).isFalse();
            assertThat(agree(member, memberCsrf, true).path("ready").asBoolean()).isTrue();
            epoch = readyEpoch(leader);
        }

        void join() throws Exception {
            var link = issue(leader, team + "/invitations", csrf);
            assertThat(member.acceptInvitation(link.token(), memberCsrf).statusCode()).isEqualTo(200);
        }

        JsonNode agree(Browser browser, String token, boolean allowed) throws Exception {
            var body = json.createObjectNode().put("policyVersion", "meeting-audio-v1").put("allowed", allowed);
            var response = browser.write(consent, "PUT", token, body.toString());
            assertThat(response.statusCode()).isEqualTo(200);
            return json.readTree(response.body());
        }

        String readyEpoch(Browser browser) throws Exception {
            var response = browser.get(consent + "?record=1");
            assertThat(response.statusCode()).isEqualTo(200);
            assertPrivateNoStore(response);
            var status = json.readTree(response.body());
            assertThat(status.path("ready").asBoolean()).isTrue();
            assertThat(status.path("epoch").asString()).matches("[a-f0-9]{32}");
            return status.path("epoch").asString();
        }

        SocketReader connect(Browser browser, UUID actor) throws Exception {
            var reader = new SocketReader(browser, watch, RECORDING_ORIGIN);
            assertThat(reader.next()).isEqualTo("ready:" + actor);
            return reader;
        }

        SocketReader connect() throws Exception { return connect(leader, owner); }
    }

    private void rejectRecordingUpgrade(Browser browser, String path, String origin) {
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> {
            try (var socket = new SocketReader(browser, path, origin)) {
                throw new AssertionError("Unexpected upgrade");
            }
        }).hasCauseInstanceOf(java.net.http.WebSocketHandshakeException.class);
    }

    @Test
    void recordingWatchRequiresSameOriginLoginLeadershipAndMatchingMeeting() throws Exception {
        var room = new RecordingRoom("access");
        var outsider = signIn("watch-outsider", "다른 팀장");
        String other = createTeamPath(outsider, csrfToken(outsider));
        String wrongRoom = other + room.consent.substring(room.team.length());
        assertError(new Browser().get(room.consent + "?record=1"), 401, "AUTH_REQUIRED");
        assertError(outsider.get(room.consent + "?record=1"), 404, "NOT_FOUND");
        assertError(outsider.get(wrongRoom + "?record=1"), 404, "NOT_FOUND");
        assertError(room.member.get(room.consent + "?record=1"), 404, "NOT_FOUND");
        assertThat(room.member.get(room.consent).statusCode()).isEqualTo(200);
        for (String query : List.of("?record=0", "?record=1&record=1")) {
            assertError(room.leader.get(room.consent + query), 400, "VALIDATION_FAILED");
        }
        rejectRecordingUpgrade(new Browser(), room.watch, RECORDING_ORIGIN);
        rejectRecordingUpgrade(room.member, room.watch, RECORDING_ORIGIN);
        rejectRecordingUpgrade(outsider, room.watch, RECORDING_ORIGIN);
        rejectRecordingUpgrade(outsider, wrongRoom + "/watch", RECORDING_ORIGIN);
        rejectRecordingUpgrade(room.leader, room.watch, "https://wrong.invalid");
        rejectRecordingUpgrade(room.leader, room.watch + "?record=1", RECORDING_ORIGIN);

        String target = ownMembershipId(room.member, room.team);
        try (var reader = room.connect()) {
            assertThat(reader.request("1:" + room.epoch)).isEqualTo("ok:1");
            assertThat(room.leader.postWithKey(room.team + "/leadership/transfer",
                    UUID.randomUUID().toString(), room.csrf, transferWrite(target)).statusCode()).isEqualTo(200);
            Thread.sleep(800); // A normal interval ensures that only revoked access blocks this valid next request.
            assertThat(reader.request("2:" + room.epoch)).isEqualTo("close:1008");
        }
        assertThat(room.leader.get(room.consent).statusCode()).isEqualTo(200);
        assertError(room.leader.get(room.consent + "?record=1"), 404, "NOT_FOUND");
        rejectRecordingUpgrade(room.leader, room.watch, RECORDING_ORIGIN);
        String epoch = room.readyEpoch(room.member);
        try (var reader = room.connect(room.member, accountId(room.member))) {
            assertThat(reader.request("1:" + epoch)).isEqualTo("ok:1");
        }
    }

    @Test
    void recordingWatchInvalidatesStaleEpochOnWithdrawalReconsentAndPolicyChange() throws Exception {
        var room = new RecordingRoom("withdraw");
        String fresh;
        try (var withdrawn = room.connect(); var regranted = room.connect()) {
            assertThat(room.agree(room.member, room.memberCsrf, false).path("ready").asBoolean()).isFalse();
            assertThat(withdrawn.request("1:" + room.epoch)).isEqualTo("close:1008");
            room.agree(room.member, room.memberCsrf, true);
            fresh = room.readyEpoch(room.leader);
            assertThat(fresh).isNotEqualTo(room.epoch);
            assertThat(regranted.request("1:" + room.epoch)).isEqualTo("close:1008");
        }
        try (var reader = room.connect()) {
            assertThat(reader.request("1:" + fresh)).isEqualTo("ok:1");
            assertThat(jdbc.update("""
                    UPDATE recording_consents SET policy_version='retired'
                    WHERE meeting_id=? AND membership_id=?
                    """, pathId(room.meeting), UUID.fromString(ownMembershipId(room.member, room.team)))).isOne();
            Thread.sleep(800);
            assertThat(reader.request("2:" + fresh)).isEqualTo("close:1008");
        }
    }

    @Test
    void recordingWatchRechecksRosterAndExactViewerJoinTime() throws Exception {
        var room = new RecordingRoom("return");
        String memberPath = room.team + "/members/" + ownMembershipId(room.member, room.team);
        try (var reader = room.connect()) {
            assertThat(room.leader.write(memberPath, "DELETE", room.csrf, null).statusCode()).isEqualTo(204);
            room.join();
            room.agree(room.member, room.memberCsrf, true);
            assertThat(room.readyEpoch(room.leader)).isNotEqualTo(room.epoch);
            assertThat(reader.request("1:" + room.epoch)).isEqualTo("close:1008");
        }
        String epoch = room.readyEpoch(room.leader);
        try (var reader = room.connect()) {
            // Isolate the captured viewer grant from the roster/consent checks.
            assertThat(jdbc.update("""
                    UPDATE memberships SET joined_at=joined_at + interval '1 second'
                    WHERE team_id=? AND account_id=?
                    """, pathId(room.team), room.owner)).isOne();
            assertThat(room.readyEpoch(room.leader)).isEqualTo(epoch);
            assertThat(reader.request("1:" + epoch)).isEqualTo("close:1008");
        }
    }

    @Test
    void recordingWatchRechecksPrincipalExpiryLogoutAndDeletionLedgerAtEachTick() throws Exception {
        var room = new RecordingRoom("session");
        var browser = room.leader;
        for (String invalidate : List.of(
                "UPDATE spring_session SET expiry_time=0 WHERE principal_name=?",
                "UPDATE spring_session SET push_logout_started=true WHERE principal_name=?",
                "UPDATE spring_session SET principal_name=gen_random_uuid()::text WHERE principal_name=?",
                """
                DELETE FROM spring_session_attributes auth USING spring_session s
                WHERE auth.session_primary_id=s.primary_id AND auth.attribute_name='SPRING_SECURITY_CONTEXT'
                    AND s.principal_name=?
                """,
                "DELETE FROM spring_session WHERE principal_name=?")) {
            try (var reader = room.connect(browser, room.owner)) {
                assertThat(jdbc.update(invalidate, room.owner.toString())).isPositive();
                assertThat(reader.request("1:" + room.epoch)).as(invalidate).isEqualTo("close:1008");
            }
            browser = signIn(room.subject, "녹음 팀장");
        }
        var deletion = UUID.randomUUID();
        try (var reader = room.connect(browser, room.owner)) {
            assertThat(jdbc.update("""
                    INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                    SELECT id, account_identity_hash(oidc_issuer, oidc_subject), ?, now()
                    FROM accounts WHERE id=?
                    """, deletion, room.owner)).isOne();
            assertThat(reader.request("1:" + room.epoch)).isEqualTo("close:1008");
        } finally {
            // The archive replay test restores all deletion requests, including synthetic team leaders.
            jdbc.update("DELETE FROM account_deletion_ledger WHERE account_id=? AND request_id=?", room.owner, deletion);
        }
    }

    @Test
    void recordingWatchRejectsMalformedSkippedAndBinaryTicks() throws Exception {
        var room = new RecordingRoom("format");
        for (String bad : List.of("0:" + room.epoch, "01:" + room.epoch, "2:" + room.epoch,
                "1:short", "1:" + "g".repeat(32), "1:" + room.epoch + "\n", "1:" + room.epoch + ":extra")) {
            try (var reader = room.connect()) {
                reader.requirePolicyClose(bad);
            }
        }
        try (var reader = room.connect()) {
            reader.requireBinaryPolicyClose();
        }
    }

    @Test
    void recordingWatchBoundsConnectionsAcrossSessionsRejectsFastAndDuplicateTicks() throws Exception {
        var room = new RecordingRoom("limits");
        var otherSession = signIn(room.subject, "녹음 팀장");
        try (var fast = room.connect(); var paced = room.connect();
             var excess = new SocketReader(otherSession, room.watch, RECORDING_ORIGIN)) {
            assertThat(excess.next()).isEqualTo("close:1013");
            assertThat(fast.request("1:" + room.epoch)).isEqualTo("ok:1");
            assertThat(fast.request("2:" + room.epoch)).isEqualTo("close:1008");
            assertThat(paced.request("1:" + room.epoch)).isEqualTo("ok:1");
            Thread.sleep(800);
            assertThat(paced.request("2:" + room.epoch)).isEqualTo("ok:2");
            Thread.sleep(800); // A replay must still fail after the rate limit has elapsed.
            assertThat(paced.request("2:" + room.epoch)).isEqualTo("close:1008");
        }
    }

    @Test
    void aiMeetingConsentFencesTranscriptionAndPreservesPublishedScope() throws Exception {
        var lead=signIn("ai-lead","팀장");var member=signIn("ai-member","참가자");
        String lc=csrfToken(lead),mc=csrfToken(member),team=createTeamPath(lead,lc);
        var link=issue(lead,team+"/invitations",lc);
        assertThat(member.acceptInvitation(link.token(),mc).statusCode()).isEqualTo(200);
        String meeting=createMeetingPath(lead,lc,team,UNSCHEDULED_MEETING),consent=meeting+"/recording-consent/me";
        var input=json.createObjectNode().put("kind","MEETING_TRANSCRIPT").put("teamId",team.substring(team.lastIndexOf('/')+1))
            .put("meetingId",meeting.substring(meeting.lastIndexOf('/')+1)).put("externalConsent",true).put("audio","data:audio/webm;base64,AQID");
        var agree=json.createObjectNode().put("policyVersion","meeting-audio-v1").put("allowed",true);
        lead.write(consent,"PUT",lc,agree.toString());
        assertError(lead.postWithKey("/api/ai/jobs",UUID.randomUUID().toString(),lc,input.toString()),403,"FORBIDDEN");
        var other=member.write(consent,"PUT",mc,agree.toString());
        input.put("recordingEpoch",json.readTree(other.body()).path("epoch").asString());
        String job=aiStart(lead,lc,input);
        var first=aiReady(lead,job);assertThat(first.path("result").path("transcriptText").asString()).as(first.toString()).isEqualTo("음성 원문 검증");
        assertThat(member.get(job).statusCode()).isEqualTo(404);
        var correction=lead.write(job+"/retry","POST",lc,"{\"correctedTranscript\":\"참가자가 고친 결정\"}");
        assertThat(correction.statusCode()).isEqualTo(202);
        var reviewed=aiReady(lead,job);
        assertThat(reviewed.path("result").path("transcriptText").asString()).isEqualTo("참가자가 고친 결정");
        var applied=lead.postWithKey(job+"/applications",UUID.randomUUID().toString(),lc,choose(reviewed.path("result").path("proposals").get(0)).toString());
        assertThat(applied.statusCode()).as(applied.body()).isEqualTo(201);
        assertThat(jdbc.queryForObject("SELECT content->'fields'->>'decision' FROM meeting_minutes_drafts WHERE meeting_id=?",String.class,UUID.fromString(input.path("meetingId").asString()))).isEqualTo("다음 실험을 진행");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM minutes_publications WHERE meeting_id=?",Integer.class,UUID.fromString(input.path("meetingId").asString()))).isZero();
        var second=lead.postWithKey(job+"/applications",UUID.randomUUID().toString(),lc,choose(reviewed.path("result").path("proposals").get(1)).toString());
        assertThat(second.statusCode()).as(second.body()).isEqualTo(201);
        String undo=job+"/applications/"+json.readTree(second.body()).get("id").asString()+"/undo";
        assertThat(lead.postWithKey(undo,UUID.randomUUID().toString(),lc,null).statusCode()).isEqualTo(200);
        member.write(consent,"PUT",mc,agree.put("allowed",false).toString());
        var revoked=json.readTree(lead.get(job).body());
        assertThat(revoked.path("status").asString()).isEqualTo("CANCELED");assertThat(revoked.path("input").isNull()).isTrue();
        assertThat(revoked.path("result").isNull()).isTrue();
        member.write(consent,"PUT",mc,agree.put("allowed",true).toString());
        assertError(lead.postWithKey("/api/ai/jobs",UUID.randomUUID().toString(),lc,input.toString()),403,"FORBIDDEN");
    }

    @Test
    void aiConfirmedRemovalAndExistingReflectionEditsCanBeUndone() throws Exception {
        var actor=signIn("ai-existing","개인 검토자");String csrf=csrfToken(actor);UUID owner=accountId(actor);
        UUID event=UUID.randomUUID(),reflection=UUID.randomUUID();
        LocalDate date=LocalDate.now(SEOUL);
        jdbc.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'원래 일정',now())",event,owner);
        jdbc.update("INSERT INTO reflections(id,owner_id,reflection_date,target_date,note,updated_at) VALUES(?,?,?,?,'원래 회고',now())",reflection,owner,date,date.plusDays(2));
        for(String type:List.of("EVENT","REFLECTION")) {
            boolean remove=type.equals("EVENT");
            var input=json.createObjectNode().put("kind","PERSONAL_PLAN").put("externalConsent",true).put("targetResource",type)
                .put("targetId",(remove?event:reflection).toString()).put("text",remove?"선택 항목 삭제":"회고를 수정");
            String job=aiStart(actor,csrf,input);var p=aiReady(actor,job).path("result").path("proposals").get(0);
            assertThat(p.path("action").asString()).isEqualTo(remove?"REMOVE":"UPDATE");
            var applied=actor.postWithKey(job+"/applications",UUID.randomUUID().toString(),csrf,choose(p).toString());
            assertThat(applied.statusCode()).as(applied.body()).isEqualTo(201);
            if(remove) assertThat(jdbc.queryForList("SELECT title FROM personal_events WHERE id=?",event)).isEmpty();
            var undo=actor.postWithKey(job+"/applications/"+json.readTree(applied.body()).path("id").asString()+"/undo",UUID.randomUUID().toString(),csrf,null);
            assertThat(undo.statusCode()).as(undo.body()).isEqualTo(200);
        }
        assertThat(jdbc.queryForObject("SELECT title FROM personal_events WHERE id=?",String.class,event)).isEqualTo("원래 일정");
        assertThat(jdbc.queryForObject("SELECT note FROM reflections WHERE id=?",String.class,reflection)).isEqualTo("원래 회고");
    }

    @Test
    void aiTeamDocumentsUseOnlyReviewedMeetingSourcesAndUndoUnsharedVersions() throws Exception {
        var actor=signIn("ai-docs","문서 검토자");String csrf=csrfToken(actor);
        String team=createTeamPath(actor,csrf),room=createMeetingPath(actor,csrf,team,UNSCHEDULED_MEETING);
        var material=registerMaterial(actor,csrf,room,TEMPLATE_MATERIAL);
        var feedback=json.createObjectNode().put("kind","FEEDBACK").put("body","실험 조건을 비교");
        feedback.set("anchor",meetingAnchor("MEETING"));
        var comment=postPlanner(actor,csrf,room+"/feedback",feedback);
        var input=json.createObjectNode().put("teamId",team.substring(team.lastIndexOf('/')+1)).put("meetingId",room.substring(room.lastIndexOf('/')+1))
            .put("text","결정과 의견을 인용").put("externalConsent",true);
        input.putArray("feedbackIds").add(comment.get("id"));input.putArray("sourceMaterialIds").add(material.get("id"));
        String last=null;
        for(String kind:List.of("TEAM_AGENDA","TEAM_SLIDES","SEMANTIC_FEEDBACK")) {
            last=aiStart(actor,csrf,input.put("kind",kind));var ready=aiReady(actor,last);
            assertThat(ready.path("status").asString()).as(ready.toString()).isEqualTo("REVIEW");
            assertThat(ready.path("input").path("sources").size()).isEqualTo(2);
            if(kind.equals("SEMANTIC_FEEDBACK")) assertThat(ready.path("result").path("clusters").get(0).path("feedbackIds").get(0)).isEqualTo(comment.get("id"));
            var created=actor.postWithKey(last+"/applications",UUID.randomUUID().toString(),csrf,choose(ready.path("result").path("proposals").get(0)).toString());
            assertThat(created.statusCode()).as(created.body()).isEqualTo(201);
            var receipt=json.readTree(created.body());
            UUID draft=UUID.fromString(receipt.path("changedResourceIds").get(0).asString());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_document_versions WHERE draft_id=? AND shared_at IS NOT NULL",Integer.class,draft)).isZero();
            assertThat(actor.postWithKey(last+"/applications/"+receipt.get("id").asString()+"/undo",UUID.randomUUID().toString(),csrf,null).statusCode()).isEqualTo(200);
        }
        jdbc.update("UPDATE materials SET revoked_at=now() WHERE id=?",UUID.fromString(material.get("id").asString()));
        assertError(actor.get(last),404,"DRAFT_SOURCE_UNAVAILABLE");
    }

    @Test
    void aiRevocationDiscardsAProviderResponseAlreadyInFlight() throws Exception {
        var actor=signIn("ai-fence","녹음자");String csrf=csrfToken(actor),team=createTeamPath(actor,csrf);
        String room=createMeetingPath(actor,csrf,team,UNSCHEDULED_MEETING),consent=room+"/recording-consent/me";
        var agreement=json.createObjectNode().put("allowed",true).put("policyVersion","meeting-audio-v1");
        var agreed=json.readTree(actor.write(consent,"PUT",csrf,agreement.toString()).body());
        var input=json.createObjectNode().put("kind","MEETING_TRANSCRIPT").put("teamId",team.substring(team.lastIndexOf('/')+1))
            .put("meetingId",room.substring(room.lastIndexOf('/')+1)).put("externalConsent",true)
            .put("recordingEpoch",agreed.path("epoch").asString()).put("text","응답 대기").put("audio","data:audio/webm;base64,AQID");
        String job=aiStart(actor,csrf,input);
        try {
            assertThat(provider.aiStarted.await(10,TimeUnit.SECONDS)).isTrue();
            var pendingStatus=json.readTree(actor.get(job).body()).path("status").asString();
            assertThat(pendingStatus).isEqualTo("RUNNING");
            assertThat(jdbc.queryForObject("SELECT status FROM ai_jobs WHERE id=?",String.class,pathId(job))).isEqualTo("RUNNING");
            com.oneul.shareroom.RecoveryDrill.mark("ai operational DB confirms running job without reading input");
            com.oneul.shareroom.RecoveryDrill.mark("ai provider waiting and job status visible to user");
            assertThat(actor.write(consent,"PUT",csrf,agreement.put("allowed",false).toString()).statusCode()).isEqualTo(200);
        } finally {provider.aiRelease.countDown();}
        assertThat(provider.aiReturned.await(5,TimeUnit.SECONDS)).isTrue();
        var result=aiReady(actor,job);
        assertThat(result.path("status").asString()).isEqualTo("CANCELED");assertThat(result.path("result").isNull()).isTrue();
        com.oneul.shareroom.RecoveryDrill.mark("ai consent withdrawal complete and late result discarded");
    }

    @Autowired
    private com.oneul.shareroom.ai.infrastructure.AiCallUsage aiUsage;

    @Test
    void exhaustedDailyBudgetKeepsOriginalAndCountsOnlyTheRetriedProviderCall() throws Exception {
        var actor = signIn("ai-quota", "한도 검토자");
        String csrf = csrfToken(actor);
        var day = LocalDate.now(SEOUL).minusDays(17);
        var noon = day.atTime(12, 0).atZone(SEOUL);
        when(clock.instant()).thenReturn(noon.toInstant());
        int limit = aiUsage.report(day).currentDailyLimit();
        for (int i = 0; i < limit; i++) aiUsage.reserve("PERSONAL_PLAN", "GENERATION");

        String memo = "한도 복구 검증 메모";
        var input = json.createObjectNode().put("kind", "PERSONAL_PLAN")
                .put("externalConsent", true).put("text", memo);
        String job = aiStart(actor, csrf, input);
        var blocked = aiReady(actor, job);
        assertThat(blocked.path("status").asString()).isEqualTo("FAILED");
        assertThat(blocked.path("errorCode").asString()).isEqualTo("DAILY_API_LIMIT");
        assertThat(blocked.path("input").path("text").asString()).isEqualTo(memo);
        assertThat(provider.quotaMemoCalls.get()).isZero();
        assertThat(aiUsage.report(day).total()).isEqualTo(limit);

        when(clock.instant()).thenReturn(noon.plusDays(1).toInstant());
        assertThat(actor.write(job + "/retry", "POST", csrf, "{}").statusCode()).isEqualTo(202);
        var reviewed = aiReady(actor, job);
        assertThat(reviewed.path("status").asString()).isEqualTo("REVIEW");
        assertThat(reviewed.path("id")).isEqualTo(blocked.path("id"));
        assertThat(reviewed.path("input").path("text").asString()).isEqualTo(memo);
        assertThat(provider.quotaMemoCalls.get()).isOne();
        var report = aiUsage.report(day.plusDays(1));
        assertThat(report.total()).isOne();
        assertThat(report.breakdown()).singleElement().satisfies(row -> {
            assertThat(row.successes()).isOne();
            assertThat(row.model()).isEqualTo("text-fixture");
            assertThat(row.inputTokens()).isEqualByComparingTo("12");
            assertThat(row.outputTokens()).isZero();
            assertThat(row.audioSeconds()).isNull();
            assertThat(row.missingUsage()).isZero();
        });
        assertThat(json.writeValueAsString(report)).doesNotContain(memo, "oneul-synthetic-131-no-credential", "data:audio");
        assertThat(report.features()).containsExactly(
                new com.oneul.shareroom.ai.infrastructure.AiCallUsage.Feature("PERSONAL_PLAN", "GENERATION", 1));
    }

    @Test
    void aiFailedJobKeepsOriginalAndRetriesWithSameId() throws Exception {
        var actor=signIn("ai-retry","입력자");String csrf=csrfToken(actor);
        var input=json.createObjectNode().put("kind","PERSONAL_AUDIO").put("text","최초 실패").put("externalConsent",true);
        String job=aiStart(actor,csrf,input);
        assertThat(aiReady(actor,job).path("status").asString()).isEqualTo("FAILED");
        assertThat(actor.write(job+"/retry","POST",csrf,"{}").statusCode()).isEqualTo(202);
        var ready=aiReady(actor,job);assertThat(ready.path("status").asString()).isEqualTo("REVIEW");
        assertThat(actor.write(job+"/input","DELETE",csrf,null).statusCode()).isEqualTo(204);
        var retained=json.readTree(actor.get(job).body());assertThat(retained.path("result").isObject()).isTrue();
        assertThat(retained.path("input").has("text")).isFalse();
        jdbc.update("UPDATE ai_jobs SET created_at=now()-interval '31 days' WHERE id=?",UUID.fromString(ready.get("id").asString()));
        assertError(actor.get(job),404,"NOT_FOUND");
        assertThat(json.readTree(actor.get("/api/ai/jobs").body()).isEmpty()).isTrue();
    }

    private HttpResponse<String> dashboardResponse(Browser actor, UUID expected, String range) throws Exception {
        return actor.client.send(HttpRequest.newBuilder(app("/api/planner/dashboard/" + range))
                .header("X-Expected-Account", expected.toString()).build(), HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode dashboard(Browser actor, UUID expected, String range) throws Exception {
        var response = dashboardResponse(actor, expected, range);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertPrivateNoStore(response);
        var value = json.readTree(response.body());
        assertThat(value.path("viewer").asString()).isEqualTo(expected.toString());
        return value;
    }

    @Test
    void dashboardBoundsCalendarRangesAndRejectsMissingOrSwitchedAccounts() throws Exception {
        var owner = signIn("dashboard-range", "달력");
        var other = signIn("dashboard-foreign", "다른 계정");
        UUID id = accountId(owner), peer = accountId(other);
        String range = "week/2028-03-05", path = "/api/planner/dashboard/" + range;
        assertError(dashboardResponse(new Browser(), id, range), 401, "AUTH_REQUIRED");
        assertError(owner.get(path), 403, "FORBIDDEN");
        assertError(dashboardResponse(owner, peer, range), 401, "AUTH_REQUIRED");
        var duplicate = HttpRequest.newBuilder(app(path)).headers("X-Expected-Account", id.toString(),
                "X-Expected-Account", id.toString()).build();
        assertError(owner.client.send(duplicate, HttpResponse.BodyHandlers.ofString()), 403, "FORBIDDEN");
        for (String invalid : List.of("year/2028-03-05", "MONTH/2028-02-29", "week/2027-02-29",
                "week/2028-3-05", "month/2028-13-01", "month/0000-01-01", "week/9999-12-31")) {
            assertError(dashboardResponse(owner, id, invalid), 400, "VALIDATION_FAILED");
        }
        var week = dashboard(owner, id, range);
        assertThat(week.path("period").asString()).isEqualTo("week");
        assertThat(week.path("start").asString()).isEqualTo("2028-02-28");
        assertThat(week.path("end").asString()).isEqualTo("2028-03-05");
        assertThat(week.path("days")).hasSize(7);
        assertThat(week).isEqualTo(dashboard(owner, id, "week/2028-02-28"));
        assertThat(week.at("/days/1")).isEqualTo(json.readTree("""
                {"date":"2028-02-29","total":0,"done":0,"schedules":0,"firstTitle":null,
                 "routineCompleted":0,"focusSeconds":0,"reflection":null}
                """));
        assertThat(dashboard(owner, id, "month/2027-02-12").path("days")).hasSize(28);
        assertThat(dashboard(owner, id, "month/9999-12-31").path("days")).hasSize(31);
        assertThat(dashboard(owner, id, "week/2027-01-01").path("start").asString()).isEqualTo("2026-12-28");
        assertThat(owner.postLogout(csrfToken(owner)).statusCode()).isEqualTo(204);
        assertError(dashboardResponse(owner, id, range), 401, "AUTH_REQUIRED");
    }

    @Test
    void dashboardUsesPlannedDatesAndSplitsSchedulesAndFocusAtSeoulMidnight() throws Exception {
        var owner = signIn("dashboard-days", "주간 회고");
        var other = signIn("dashboard-isolated", "이웃");
        UUID id = accountId(owner), peer = accountId(other);
        String csrf = csrfToken(owner);
        var now = Instant.parse("2028-02-29T15:05:00Z");
        when(clock.instant()).thenReturn(now);
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,planned_date,completed_at,due_at,deleted_at)
                VALUES (gen_random_uuid(),?,'다음 날 완료','2028-02-29','2028-02-29 15:01Z',NULL,NULL),
                       (gen_random_uuid(),?,'미완료','2028-02-29',NULL,'2028-03-01 01:00Z',NULL),
                       (gen_random_uuid(),?,'기한만 지정',NULL,NULL,'2028-02-29 01:00Z',NULL),
                       (gen_random_uuid(),?,'삭제','2028-02-29',NULL,NULL,now()),
                       (gen_random_uuid(),?,'다른 계정','2028-02-29',NULL,NULL,NULL)
                """, id, id, id, id, peer);
        jdbc.update("""
                INSERT INTO study_intervals(id,account_id,timer_id,started_at,ends_at)
                VALUES (gen_random_uuid(),?,gen_random_uuid(),'2028-02-29 14:54:20Z','2028-02-29 14:55Z'),
                       (gen_random_uuid(),?,gen_random_uuid(),'2028-02-29 14:59:30Z','2028-02-29 15:20Z'),
                       (gen_random_uuid(),?,gen_random_uuid(),'2028-02-29 14:00Z','2028-02-29 14:01Z')
                """, id, id, peer);
        var event = json.createObjectNode().put("title", "월말 약속")
                .put("startsAt", "2028-02-29T23:30:00+09:00").put("endsAt", "2028-03-02T00:00:00+09:00")
                .put("memo", "약속 상세에만 표시");
        postPlanner(owner, csrf, "/api/planner/events", event);
        postPlanner(owner, csrf, "/api/planner/events", event.deepCopy().put("title", "두 번째 약속")
                .put("startsAt", "2028-02-29T23:35:00+09:00").putNull("endsAt"));
        String path = "/api/planner/reflections/2028-02-29";
        String key = UUID.randomUUID().toString();
        var edit = json.createObjectNode().put("note", "이번 달 마무리").put("targetDate", "2028-03-01");
        edit.putArray("moveTasks");
        var saved = owner.putWithKey(path, key, csrf, edit.toString());
        assertThat(saved.statusCode()).as(saved.body()).isEqualTo(200);
        assertThat(owner.putWithKey(path, key, csrf, edit.toString()).body()).isEqualTo(saved.body());
        assertThat(owner.putWithKey("/api/planner/reflections/2028-02-28", UUID.randomUUID().toString(),
                csrf, edit.deepCopy().putNull("note").toString()).statusCode()).isEqualTo(200);
        var month = dashboard(owner, id, "month/2028-02-15");
        assertThat(month.path("days")).hasSize(29);
        assertThat(month.path("start").asString()).isEqualTo("2028-02-01");
        assertThat(month.path("end").asString()).isEqualTo("2028-02-29");
        assertThat(month.at("/days/27/reflection/note").isNull()).isTrue();
        assertThat(month.at("/days/27/reflection/updatedAt").asString()).isEqualTo(now.toString());
        var week = dashboard(owner, id, "week/2028-03-01");
        assertThat(week.at("/days/1")).isEqualTo(month.at("/days/28")).isEqualTo(json.readTree("""
                {"date":"2028-02-29","total":2,"done":1,"schedules":2,"firstTitle":"월말 약속",
                 "routineCompleted":0,"focusSeconds":70,"reflection":{"note":"이번 달 마무리","updatedAt":"2028-02-29T15:05:00Z"}}
                """));
        assertThat(week.at("/days/2")).isEqualTo(json.readTree("""
                {"date":"2028-03-01","total":0,"done":0,"schedules":1,"firstTitle":"월말 약속",
                 "routineCompleted":0,"focusSeconds":300,"reflection":null}
                """));
        assertThat(week.at("/days/3/schedules").asInt()).isZero();
        assertThat(week.toString()).doesNotContain("약속 상세에만 표시", "다음 날 완료");
        var neighbor = dashboard(other, peer, "week/2028-03-01");
        assertThat(neighbor.at("/days/1")).isEqualTo(json.readTree("""
                {"date":"2028-02-29","total":1,"done":0,"schedules":0,"firstTitle":null,
                 "routineCompleted":0,"focusSeconds":60,"reflection":null}
                """));
        assertThat(neighbor.toString()).doesNotContain("월말 약속", "이번 달 마무리");
        assertThat(owner.putWithKey(path, UUID.randomUUID().toString(), csrf,
                edit.put("note", "수정한 회고").toString()).statusCode()).isEqualTo(200);
        assertThat(dashboard(owner, id, "month/2028-02-29").at("/days/28/reflection/note").asString())
                .isEqualTo("수정한 회고");
    }

    private HttpResponse<String> panelResponse(Browser actor, UUID expected, String day) throws Exception {
        var request = HttpRequest.newBuilder(app("/api/today/panels?date=" + day))
                .header("X-Expected-Account", expected.toString()).build();
        return actor.client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode assertTodayPanelsMatch(Browser actor, UUID viewer, String day) throws Exception {
        var response = panelResponse(actor, viewer, day);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertPrivateNoStore(response);
        var expected = json.createObjectNode().put("viewer", viewer.toString()).put("date", day);
        var endpoints = Map.of(
                "badge", "/api/inbox/unread-count",
                "stages", "/api/today/live-stages",
                "routine", "/api/planner/days/" + day + "/routine?includeTemplates=1",
                "reflection", "/api/planner/reflections/" + day + "/candidates",
                "week", "/api/planner/weeks/" + day,
                "targets", "/api/ai/planner-targets?date=" + day,
                "jobs", "/api/ai/jobs",
                "files", "/api/files");
        for (var item : endpoints.entrySet()) {
            var part = actor.get(item.getValue());
            assertThat(part.statusCode()).as(item.getValue()).isEqualTo(200);
            expected.set(item.getKey(), json.readTree(part.body()));
        }
        var panels = json.readTree(response.body());
        assertThat(panels).isEqualTo(expected);
        return panels;
    }

    @Test
    void todayPanelsAdvertisesOnlyOnTodayEntryAndRejectsMissingOrStaleViewers() throws Exception {
        var owner = signIn("panels-empty", "첫 방문");
        var other = signIn("panels-different", "다른 계정");
        UUID id = accountId(owner), otherId = accountId(other);
        when(clock.instant()).thenReturn(Instant.parse("2028-02-28T15:00:00Z"));
        var ordinary = owner.get("/api/me");
        assertThat(ordinary.headers().firstValue("X-Today-Panels")).isEmpty();
        var entry = owner.todayEntry();
        assertThat(entry.statusCode()).isEqualTo(200);
        assertPrivateNoStore(entry);
        assertThat(entry.headers().allValues("X-Today-Panels")).containsExactly("1");
        var expected = json.createObjectNode().put("viewer", id.toString());
        expected.set("account", json.readTree(ordinary.body()));
        expected.set("day", json.readTree(owner.get("/api/today?pagedUnplanned=true").body()));
        assertThat(json.readTree(entry.body())).isEqualTo(expected);
        String day = "2028-02-29";
        assertThat(expected.path("day").path("date").asString()).isEqualTo(day);
        assertError(panelResponse(new Browser(), id, day), 401, "AUTH_REQUIRED");
        assertError(owner.get("/api/today/panels?date=" + day), 403, "FORBIDDEN");
        assertError(panelResponse(owner, otherId, day), 401, "AUTH_REQUIRED");
        assertError(panelResponse(other, id, day), 401, "AUTH_REQUIRED");
        var undated = HttpRequest.newBuilder(app("/api/today/panels"))
                .header("X-Expected-Account", id.toString()).build();
        assertError(owner.client.send(undated, HttpResponse.BodyHandlers.ofString()), 400, "VALIDATION_FAILED");
        for (String invalid : List.of("", "2027-02-29", "2028-13-01", "bad-date", day + "&date=2028-03-01")) {
            assertError(panelResponse(owner, id, invalid), 400, "VALIDATION_FAILED");
        }
        var panels = assertTodayPanelsMatch(owner, id, day);
        assertThat(panels.path("jobs")).isEmpty();
        assertThat(panels.path("files").path("items")).isEmpty();
        assertThat(panels.path("reflection").path("candidates")).isEmpty();
        assertThat(panels.path("week").path("days")).hasSize(7);
        assertThat(owner.postLogout(csrfToken(owner)).statusCode()).isEqualTo(204);
        assertError(panelResponse(owner, id, day), 401, "AUTH_REQUIRED");
        assertTodayPanelsMatch(other, otherId, day);
    }

    @Test
    void todayPanelsRetainsPrivatePageBoundariesAndDoesNotPrepareDefaultRoutine() throws Exception {
        var owner = signIn("panels-planner", "계획자");
        var other = signIn("panels-empty-neighbor", "다른 사용자");
        String csrf = csrfToken(owner), day = "2028-02-29";
        UUID id = accountId(owner);
        when(clock.instant()).thenReturn(Instant.parse("2028-02-28T15:00:00Z"));
        var template = postPlanner(owner, csrf, "/api/planner/routine-templates", (ObjectNode) json.readTree("""
                {"title":"개인 양식","items":[
                 {"id":null,"title":"혼자 독서","repeat":"DAILY","startsLocalTime":"09:00","quantity":"10쪽"}]}
                """));
        String choice = json.createObjectNode().set("templateId", template.get("id")).toString();
        assertThat(owner.write("/api/planner/routine-default", "PUT", csrf, choice).statusCode()).isEqualTo(200);
        var unprepared = assertTodayPanelsMatch(owner, id, day);
        assertThat(unprepared.path("routine").path("templates")).hasSize(1);
        assertThat(unprepared.path("routine").path("templateId").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM routine_days WHERE owner_id=?", Long.class, id)).isZero();
        assertThat(owner.write("/api/planner/days/" + day + "/routine", "PUT", csrf, "{\"templateId\":null}")
                .statusCode()).isEqualTo(200);
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,planned_date,created_at)
                VALUES (gen_random_uuid(),?,'오늘만 할 일','2028-02-29',now()),
                       (gen_random_uuid(),?,'다음날 할 일','2028-03-01',now())
                """, id, id);
        jdbc.update("""
                INSERT INTO reflections(id,owner_id,reflection_date,target_date,note,updated_at)
                VALUES(gen_random_uuid(),?,'2028-02-29','2028-03-01','개인 회고',now())
                """, id);
        try {
            // Unique timestamps make the first 50 job IDs and their order independently checkable.
            jdbc.update("""
                    INSERT INTO ai_jobs(id,owner_id,kind,status,created_at)
                    SELECT gen_random_uuid(),?,'PERSONAL_PLAN','CANCELED',now()-n*interval '1 second'
                    FROM generate_series(1,51) n
                    """, id);
            jdbc.update("""
                    WITH docs AS (SELECT gen_random_uuid() AS file_id,n FROM generate_series(1,21) n)
                    INSERT INTO file_assets(id,root_id,version,owner_id,kind,name,content_type,content,size,created_at)
                    SELECT file_id,file_id,1,?,'ATTACHMENT','panel-only-'||n||'.txt','text/plain',
                           decode('41','hex'),1,now() FROM docs
                    """, id);
            var panels = assertTodayPanelsMatch(owner, id, day);
            assertThat(panels.path("routine").path("entries")).hasSize(1);
            assertThat(panels.path("reflection").path("reflection").path("note").asString()).isEqualTo("개인 회고");
            assertThat(panels.path("reflection").path("candidates").get(0).path("title").asString()).isEqualTo("오늘만 할 일");
            assertThat(panels.path("targets")).hasSize(2);
            assertThat(panels.path("jobs")).hasSize(50);
            assertThat(panels.path("files").path("items")).hasSize(20);
            assertThat(panels.path("files").path("nextCursor").asString()).isNotBlank();
            var tomorrow = assertTodayPanelsMatch(owner, id, "2028-03-01");
            assertThat(tomorrow.path("routine").path("entries")).isEmpty();
            assertThat(tomorrow.path("reflection").path("candidates").get(0).path("title").asString()).isEqualTo("다음날 할 일");
            var neighbor = assertTodayPanelsMatch(other, accountId(other), day);
            assertThat(neighbor.toString()).doesNotContain("혼자 독서", "개인 회고", "panel-only-", "오늘만 할 일");
            assertThat(neighbor.path("jobs")).isEmpty();
        } finally {
            jdbc.update("DELETE FROM file_assets WHERE owner_id=? AND name LIKE 'panel-only-%'", id);
            jdbc.update("DELETE FROM ai_jobs WHERE owner_id=? AND kind='PERSONAL_PLAN' AND status='CANCELED'", id);
        }
    }

    @Test
    void todayPanelsMatchesSavedMovesLinkedSchedulesAndWeeklyCompletions() throws Exception {
        var owner = signIn("panels-moves", "회고 작성자");
        UUID viewer = accountId(owner);
        String csrf = csrfToken(owner), day = "2030-06-12", next = "2030-06-13";
        when(clock.instant()).thenReturn(Instant.parse("2030-06-12T10:00:00Z"));

        var template = postPlanner(owner, csrf, "/api/planner/routine-templates", (ObjectNode) json.readTree("""
                {"title":"매일 읽기","items":[
                 {"id":null,"title":"신문 읽기","repeat":"DAILY","startsLocalTime":"08:00","quantity":"한 편"}]}
                """));
        String routine = "/api/planner/days/" + day + "/routine";
        var selection = json.createObjectNode().set("templateId", template.get("id"));
        var prepared = owner.write(routine, "PUT", csrf, selection.toString());
        assertThat(prepared.statusCode()).isEqualTo(200);
        String entry = json.readTree(prepared.body()).at("/entries/0/id").asString();
        assertThat(owner.write(routine + "-entries/" + entry, "PATCH", csrf,
                "{\"status\":\"DONE\",\"expectedVersion\":1}").statusCode()).isEqualTo(200);

        String tasks = "/api/planner/tasks";
        var plan = json.createObjectNode().put("title", "내일 계속할 일").put("plannedDate", day)
                .put("dueAt", "2030-06-12T11:00:00Z").put("memo", "기한 유지");
        var moved = postPlanner(owner, csrf, tasks, plan);
        var pending = postPlanner(owner, csrf, tasks, plan.deepCopy().put("title", "남은 일"));
        var done = postPlanner(owner, csrf, tasks, plan.deepCopy().put("title", "끝낸 일"));
        assertThat(owner.write("/api/today/tasks/" + done.get("id").asString(), "PATCH", csrf,
                "{\"isCompleted\":true,\"expectedVersion\":1}").statusCode()).isEqualTo(200);
        var event = postPlanner(owner, csrf, "/api/planner/events",
                json.createObjectNode().put("title", "독서 모임").put("startsAt", "2030-06-12T01:00:00Z")
                        .putNull("endsAt").putNull("memo"));
        var save = json.createObjectNode().put("note", "다음 날 이어서").put("targetDate", next);
        save.putArray("moveTasks").addObject().put("taskId", moved.get("id").asString()).put("expectedVersion", 1);
        save.putArray("scheduleIds").add(event.get("id").asString());
        var saved = owner.putWithKey("/api/planner/reflections/" + day, UUID.randomUUID().toString(), csrf, save.toString());
        assertThat(saved.statusCode()).isEqualTo(200);

        var panels = assertTodayPanelsMatch(owner, viewer, day);
        assertThat(panels.at("/routine/entries/0/status").asString()).isEqualTo("DONE");
        var reflection = panels.at("/reflection/reflection");
        assertThat(reflection).isEqualTo(json.readTree(saved.body()));
        assertThat(reflection.get("scheduleIds")).isEqualTo(save.get("scheduleIds"));
        assertThat(reflection.get("movedTaskIds")).containsExactly(moved.get("id"));
        assertThat(reflection.at("/movedTasks/0/title")).isEqualTo(moved.get("title"));
        assertThat(reflection.at("/movedTasks/0/targetDate").asString()).isEqualTo(next);
        assertThat(panels.at("/reflection/candidates")).containsExactly(pending);
        assertThat(panels.at("/week/days/2")).isEqualTo(json.createObjectNode().put("date", day)
                .put("planned", 2).put("completed", 1).put("routineCompleted", 1));
        assertThat(panels.at("/week/days/3/planned").asInt()).isOne();
        var summary = dashboard(owner, viewer, "week/" + day);
        assertThat(summary.at("/days/2/routineCompleted").asInt()).isOne();
        assertThat(summary.at("/days/2/total").asInt()).isEqualTo(2);
        assertThat(summary.at("/days/2/done").asInt()).isOne();
        assertThat(summary.at("/days/3/total").asInt()).isOne();
        assertThat(summary.at("/days/2/reflection/note")).isEqualTo(save.get("note"));
        assertThat(panels.path("targets")).hasSize(2);
        assertThat(panels.path("targets").toString()).contains(entry, "ROUTINE", "REFLECTION");

        var tomorrow = assertTodayPanelsMatch(owner, viewer, next);
        assertThat(tomorrow.get("week")).isEqualTo(panels.get("week"));
        assertThat(tomorrow.at("/reflection/candidates")).hasSize(1);
        var transferred = tomorrow.at("/reflection/candidates/0");
        assertThat(transferred.get("id")).isEqualTo(moved.get("id"));
        assertThat(transferred.get("plannedDate").asString()).isEqualTo(next);
        assertThat(transferred.get("dueAt")).isEqualTo(moved.get("dueAt"));
        assertThat(tomorrow.path("targets")).isEmpty();
    }

    @Test
    void todayPanelsRechecksLiveStageAndUnreadMembershipAfterRemoval() throws Exception {
        var leader = signIn("panels-host", "발표자");
        var member = signIn("panels-viewer", "참여자");
        String a = csrfToken(leader), b = csrfToken(member);
        UUID id = accountId(member);
        String team = createTeamPath(leader, a);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b)
                .statusCode()).isEqualTo(200);
        String membership = ownMembershipId(member, team);
        String meeting = createMeetingPath(leader, a, team, UNSCHEDULED_MEETING);
        var draft = postPlanner(leader, a, meeting + "/drafts", (ObjectNode) json.readTree("""
                {"kind":"PRESENTATION","title":"팀 한정 발표","meetingPurpose":"PROJECT",
                 "templateVersionId":null,"sourceMaterialIds":[],
                 "interview":{"role":"PRESENTER","topic":"공유 주제","message":"공유 요점","evidence":"검토할 근거"}}
                """));
        String deck = draft.get("id").asString();
        assertThat(leader.write(meeting + "/drafts/" + deck + "/share", "PUT", a, versionWrite(1))
                .statusCode()).isEqualTo(200);
        var stage = json.createObjectNode().put("status", "LIVE").put("mode", "SLIDES").put("materialId", deck)
                .put("materialVersion", 1).put("slideIndex", 1).put("expectedVersion", 1);
        String stagePath = meeting + "/stage";
        assertThat(leader.write(stagePath, "PUT", a, stage.toString()).statusCode()).isEqualTo(200);
        try {
            assertThat(leader.postWithKey(team + "/chat", UUID.randomUUID().toString(), a, "{\"body\":\"새 알림\"}")
                    .statusCode()).isEqualTo(204);
            String day = LocalDate.now(SEOUL).toString();
            var before = assertTodayPanelsMatch(member, id, day);
            assertThat(before.path("stages").path("items")).hasSize(1);
            assertThat(before.path("badge").path("interactions").asInt()).isOne();
            assertThat(leader.write(team + "/members/" + membership, "DELETE", a, null).statusCode()).isEqualTo(204);
            var after = assertTodayPanelsMatch(member, id, day);
            assertThat(after.path("stages").path("items")).isEmpty();
            assertThat(after.path("badge").path("interactions").asInt()).isZero();
            assertThat(after.toString()).doesNotContain(deck);
        } finally {
            stage.put("status", "ENDED").put("expectedVersion", 2);
            assertThat(leader.write(stagePath, "PUT", a, stage.toString()).statusCode()).isEqualTo(200);
        }
    }

    @Test
    void todayEntryKeepsAnEmptyDayButNeverReusesPriorRightsOrIgnoresTheLedger() throws Exception {
        var user = signIn("today-entry-rights", "나래");
        UUID id = accountId(user);
        jdbc.update("INSERT INTO ai_usage_readers (account_id) VALUES (?)", id);
        jdbc.update("INSERT INTO incident_operators (account_id) VALUES (?)", id);
        var first = user.todayEntry();
        assertThat(first.statusCode()).isEqualTo(200);
        var body = json.readTree(first.body());
        assertThat(body.path("account")).isEqualTo(json.readTree(user.get("/api/me").body()));
        assertThat(body.path("account").path("aiUsage").asBoolean()).isTrue();
        assertThat(body.path("account").path("incidentOperator").asBoolean()).isTrue();
        assertThat(body.path("day")).isEqualTo(json.readTree(user.get("/api/today?pagedUnplanned=true").body()));
        jdbc.update("DELETE FROM ai_usage_readers WHERE account_id = ?", id);
        jdbc.update("UPDATE incident_operators SET revoked_at = now() WHERE account_id = ?", id);
        var revoked = user.todayEntry();
        assertThat(revoked.statusCode()).isEqualTo(200);
        assertThat(json.readTree(revoked.body()).path("account")).isEqualTo(json.readTree(user.get("/api/me").body()));
        jdbc.update("""
                INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                SELECT id, account_identity_hash(oidc_issuer, oidc_subject), gen_random_uuid(), now()
                FROM accounts WHERE id = ?
                """, id);
        assertError(user.todayEntry(), 401, "AUTH_REQUIRED");
    }

    @Test
    void teamsEntryOnlyIncludesTheVerifiedViewersTeams() throws Exception {
        assertError(new Browser().teamsEntry(), 401, "AUTH_REQUIRED");
        var owner = signIn("teams-entry-owner", "가람");
        var other = signIn("teams-entry-other", "다온");
        assertThat(owner.createTeam(UUID.randomUUID().toString(), csrfToken(owner),
                "{\"name\":\"오프라인 독서회\"}").statusCode()).isEqualTo(201);
        var plain = owner.get("/api/me");
        assertThat(json.readTree(plain.body()).has("items")).isFalse();
        assertThat(plain.headers().allValues("Vary").toString()).contains("X-Include-Teams");
        var entry = owner.teamsEntry();
        assertThat(entry.statusCode()).isEqualTo(200);
        assertThat(entry.headers().allValues("Cache-Control").toString()).contains("private", "no-store");
        assertThat(entry.headers().allValues("Vary").toString()).contains("X-Include-Teams", "X-Include-Today");
        var body = json.readTree(entry.body());
        assertThat(body.path("account")).isEqualTo(json.readTree(plain.body()));
        assertThat(body.path("viewer").asString()).isEqualTo(accountId(owner).toString());
        assertThat(body.path("items")).isEqualTo(json.readTree(owner.get("/api/teams").body()).path("items"));
        assertThat(body.path("items").size()).isEqualTo(1);
        assertThat(json.readTree(other.teamsEntry().body()).path("items").size()).isZero();
    }

    @Test
    void todayEntryMatchesThePagedDayAndNeverSharesItBetweenViewers() throws Exception {
        var owner = signIn("today-entry-owner", "가람");
        var other = signIn("today-entry-other", "다온");
        when(clock.instant()).thenReturn(Instant.parse("2026-12-24T15:00:00Z"));
        UUID id = accountId(owner);
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,created_at)
                SELECT gen_random_uuid(), ?, '비공개 항목 ' || n, now() - n * interval '1 hour'
                FROM generate_series(1,22) AS n
                """, id);
        var old = owner.get("/api/me");
        assertThat(old.headers().allValues("Vary").toString()).contains("X-Include-Today");
        var entry = owner.todayEntry();
        assertThat(entry.statusCode()).isEqualTo(200);
        assertThat(entry.headers().allValues("Vary").toString()).contains("X-Include-Today");
        assertThat(entry.headers().firstValue("Cache-Control").orElseThrow()).contains("private", "no-store");
        var body = json.readTree(entry.body());
        assertThat(body.path("viewer").asString()).isEqualTo(id.toString());
        assertThat(body.path("account")).isEqualTo(json.readTree(old.body()));
        assertThat(body.path("day")).isEqualTo(json.readTree(owner.get("/api/today?pagedUnplanned=true").body()));
        assertThat(body.path("day").path("unplannedTasks")).hasSize(20);
        assertThat(body.path("day").path("unplannedNextCursor").asString()).isNotBlank();
        assertThat(body.path("day").path("date").asString()).isEqualTo("2026-12-25");
        assertThat(other.todayEntry().body()).doesNotContain("비공개 항목");
        jdbc.update("UPDATE accounts SET deleted_at=now() WHERE id=?", id);
        assertError(owner.todayEntry(), 401, "AUTH_REQUIRED");
        jdbc.update("UPDATE spring_session SET last_access_time=0,expiry_time=0 WHERE principal_name=?",
                accountId(other).toString());
        assertError(other.todayEntry(), 401, "AUTH_REQUIRED");
    }

    private final class StudyClient {
        final Browser browser;
        final UUID id;
        final String csrf;

        StudyClient(String subject) throws Exception {
            browser = signIn(subject, subject);
            id = accountId(browser);
            csrf = csrfToken(browser);
        }

        HttpRequest command(String key, String name, Object data) {
            var method = name.equals("timer") ? "POST" : "PUT";
            return browser.writeRequest("/api/study/" + name, method, csrf, json.writeValueAsString(data))
                    .header("Idempotency-Key", key).header("X-Expected-Account", id.toString()).build();
        }

        HttpResponse<String> send(HttpRequest request) throws Exception {
            return browser.client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        JsonNode ok(HttpRequest request) throws Exception {
            var response = send(request);
            assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
            assertPrivateNoStore(response);
            return json.readTree(response.body());
        }

        JsonNode get(String name) throws Exception {
            return ok(HttpRequest.newBuilder(app("/api/study/" + name)).header("X-Expected-Account", id.toString()).build());
        }

        JsonNode timer(String action, String session) throws Exception {
            return ok(command(UUID.randomUUID().toString(), "timer", Map.of("action", action, "sessionId", session)));
        }

        HttpRequest goal(String key, int version, String date, Object daily, Object minutes) {
            return command(key, "goal", Map.of("expectedVersion", version, "date", date, "daily", daily, "minutes", minutes));
        }

        JsonNode start(int minutes, String taskId) throws Exception {
            return ok(command(UUID.randomUUID().toString(), "timer", taskId == null
                    ? Map.of("action","START","minutes",minutes)
                    : Map.of("action","START","minutes",minutes,"taskId",taskId)));
        }

        String friendsWith(StudyClient peer) throws Exception {
            var body = json.writeValueAsString(Map.of("accountId", peer.id));
            assertThat(browser.write("/api/friends", "POST", csrf, body).statusCode()).isEqualTo(204);
            var relation = friendEntryItems(peer.browser).get(0).get("id").asString();
            assertThat(peer.browser.write("/api/friends/" + relation + "/accept", "POST", peer.csrf, null)
                    .statusCode()).isEqualTo(204);
            return relation;
        }

        JsonNode overlap() throws Exception {
            return get("friends").get("friends").get(0).get("overlapWeek");
        }

        JsonNode share(String mode, String... ids) throws Exception {
            return ok(command(UUID.randomUUID().toString(), "sharing",
                    Map.of("mode", mode, "friendIds", ids, "expected", get("friends").path("sharing"))));
        }
    }

    @Test
    void studyGoalFollowsOwnerAcrossDevicesAndOnlyTheAllocationExpiresAtSeoulMidnight() throws Exception {
        var pc = new StudyClient("goal-owner");
        var phone = new StudyClient("goal-owner");
        var peer = new StudyClient("goal-peer");
        var friend = pc.friendsWith(peer);
        when(clock.instant()).thenReturn(Instant.parse("2026-12-28T14:59:00Z"));
        var date = "2026-12-28";
        var first = UUID.randomUUID();
        var second = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,planned_date,due_at)
                VALUES (?,?,'개인 목표','2026-12-28',NULL),(?,?,'마감',NULL,'2026-12-27 15:00Z')
                """, first, pc.id, second, pc.id);
        var initial = pc.get("me").get("goal");
        assertThat(initial.get("version").asInt()).isZero();
        assertThat(initial.get("daily").asInt()).isEqualTo(180);
        assertThat(initial.get("minutes")).isEmpty();
        String key = UUID.randomUUID().toString();
        var body = pc.goal(key, 0, date, 230, Map.of(first, 41, second, 70));
        var saved = pc.ok(body).get("goal");
        assertThat(saved.get("version").asInt()).isOne();
        assertThat(saved.get("daily").asInt()).isEqualTo(230);
        assertThat(saved.get("minutes").get(first.toString()).asInt()).isEqualTo(41);
        assertThat(saved.get("minutes").get(second.toString()).asInt()).isEqualTo(70);
        assertThat(phone.get("me").get("goal")).isEqualTo(saved);
        assertThat(phone.get("friends").get("goal")).isEqualTo(saved);
        assertThat(pc.share("BOTH", friend).get("goal")).isEqualTo(saved);
        assertThat(phone.start(25, first.toString()).get("goal")).isEqualTo(saved);
        var shared = peer.get("friends");
        var visible = shared.get("friends").get(0);
        assertThat(visible.has("goal") || visible.has("daily") || visible.has("minutes")).isFalse();
        assertThat(visible.toString()).doesNotContain(first.toString(), second.toString());
        assertThat(shared.get("goal")).isEqualTo(initial);
        assertThat(pc.ok(body).get("goal")).isEqualTo(saved);
        assertError(pc.send(pc.goal(key, 0, date, 231, Map.of())), 409, "IDEMPOTENCY_KEY_REUSED");
        when(clock.instant()).thenReturn(Instant.parse("2026-12-28T15:00:00Z"));
        var next = phone.get("me");
        assertThat(next.get("date").asString()).isEqualTo("2026-12-29");
        assertThat(next.get("goal").get("minutes")).isEmpty();
        assertThat(next.get("goal").get("daily").asInt()).isEqualTo(230);
        assertError(pc.send(pc.goal(UUID.randomUUID().toString(), 1, date, 32, Map.of())), 409, "VERSION_CONFLICT");
        var manual = phone.ok(phone.goal(UUID.randomUUID().toString(), 1, "2026-12-29", 1440, Map.of()));
        assertThat(manual.get("goal").get("version").asInt()).isEqualTo(2);
        assertThat(manual.get("goal").get("daily").asInt()).isEqualTo(1440);
        assertThat(manual.get("session")).isEqualTo(next.get("session"));
        assertThat(pc.ok(body).get("goal")).isEqualTo(manual.get("goal"));
        jdbc.update("UPDATE accounts SET deleted_at=now() WHERE id=?", pc.id);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_goals WHERE account_id=?",Integer.class,pc.id)).isZero();
    }

    @Test
    void studyGoalRejectsASecondImportAndConcurrentEditsWithoutOverwritingAPlan() throws Exception {
        var a = new StudyClient("goal-race");
        var b = new StudyClient("goal-race");
        var date = a.get("me").get("date").asString();
        for (int version : List.of(0,1)) {
            var left = a.goal(UUID.randomUUID().toString(), version, date, 1, Map.of());
            var right = b.goal(UUID.randomUUID().toString(), version, date, 137, Map.of());
            var one = a.browser.client.sendAsync(left, HttpResponse.BodyHandlers.ofString());
            var two = b.browser.client.sendAsync(right, HttpResponse.BodyHandlers.ofString());
            assertThat(List.of(one.join().statusCode(), two.join().statusCode())).containsExactlyInAnyOrder(200,409);
            var winner = one.join().statusCode() == 200 ? one.join() : two.join();
            var goal = json.readTree(winner.body()).get("goal");
            assertThat(goal.get("version").asInt()).isEqualTo(version + 1);
            assertThat(a.get("me").get("goal")).isEqualTo(goal);
            assertThat(b.get("me").get("goal")).isEqualTo(goal);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_goals WHERE account_id=?", Integer.class,a.id)).isOne();
    }

    @Test
    void studyGoalValidatesAccountDateAndEveryPersonalTaskBeforeCommitting() throws Exception {
        var me = new StudyClient("goal-input");
        var other = new StudyClient("goal-other");
        when(clock.instant()).thenReturn(Instant.parse("2026-12-28T09:00:00Z"));
        var date = "2026-12-28";
        var key = UUID.randomUUID().toString();
        var task = UUID.randomUUID();
        var stale = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,planned_date)
                VALUES (?,?,'오늘','2026-12-28'),(?,?,'내일','2026-12-29')
                """, task, me.id, stale, me.id);
        var path = "/api/study/goal";
        assertError(me.browser.write(path,"PUT",null,"{}"), 403, "CSRF_INVALID");
        assertError(me.send(me.browser.writeRequest(path, "PUT", me.csrf, "{}").header("Idempotency-Key", key)
                .header("X-Expected-Account", other.id.toString()).build()), 401, "AUTH_REQUIRED");
        for (Object invalid : List.of(-1,0,1441,1.5,12345678900L,true,"5")) {
            assertError(me.send(me.goal(key,0,date,invalid,Map.of())),400,"VALIDATION_FAILED");
            assertError(me.send(me.goal(key,0,date,1,Map.of(task,invalid))),400,"VALIDATION_FAILED");
        }
        assertError(me.send(me.goal(key,-1,date,1,Map.of())),400,"VALIDATION_FAILED");
        assertError(me.send(me.goal(key,0,"2026-02-29",1,Map.of())),400,"VALIDATION_FAILED");
        assertError(me.send(me.goal(key,0,date,1,List.of())),400,"VALIDATION_FAILED");
        assertError(me.send(me.goal(key,0,date,1,Map.of("bad",2))),400,"VALIDATION_FAILED");
        assertError(me.send(me.goal(key,0,date,1,Map.of(task,1440,stale,1))),400,"VALIDATION_FAILED");
        assertError(me.send(me.goal(key,0,date,1,Map.of(task,2,stale,1))),409,"VERSION_CONFLICT");
        assertError(other.send(other.goal(key,0,date,1,Map.of(task,10))),409,"VERSION_CONFLICT");
        assertThat(me.get("me").get("goal").get("version").asInt()).isZero();
        var saved = me.ok(me.goal(key,0,date,1,Map.of(task,1440))).get("goal");
        jdbc.update("UPDATE personal_tasks SET deleted_at=now() WHERE id=?",task);
        assertError(me.send(me.goal(UUID.randomUUID().toString(),1,date,5,Map.of(task,30))),409,"VERSION_CONFLICT");
        assertThat(me.get("me").get("goal")).isEqualTo(saved);
    }

    @Test
    void studyTaskLinkIsPrivateAndSurvivesRetriesPauseAndTaskRemoval() throws Exception {
        var me = new StudyClient("books-owner");
        var peer = new StudyClient("books-other");
        var friend = me.friendsWith(peer);
        var at = Instant.parse("2026-12-28T04:00:00Z");
        when(clock.instant()).thenReturn(at);
        me.share("BOTH", friend);
        var task = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_tasks(id,owner_id,title,planned_date) VALUES (?,?,'비밀 과제','2026-12-28')",
                task, me.id);
        var key = UUID.randomUUID().toString();
        var body = Map.of("action","START","minutes",25,"taskId",task);
        assertError(peer.send(peer.command(key,"timer",body)),404,"NOT_FOUND");
        assertError(me.send(me.command(key,"timer",Map.of("action","START","minutes",25,"taskId","bad"))),
                400,"VALIDATION_FAILED");
        var command = me.command(key,"timer",body);
        var start = me.ok(command).get("session");
        assertThat(start.get("taskId").asString()).isEqualTo(task.toString());
        var session = start.get("id").asString();
        assertThat(me.ok(command).get("session")).isEqualTo(start);
        assertError(me.send(me.command(key,"timer",Map.of("action","START","minutes",25))),
                409,"IDEMPOTENCY_KEY_REUSED");
        assertError(me.send(me.command(UUID.randomUUID().toString(),"timer",
                Map.of("action","PAUSE","sessionId",session,"taskId",task))),400,"VALIDATION_FAILED");
        when(clock.instant()).thenReturn(at.plusMillis(62750));
        var paused = me.timer("PAUSE",session);
        assertThat(paused.get("taskSeconds").get(task.toString()).asInt()).isEqualTo(62);
        jdbc.update("UPDATE personal_tasks SET planned_date='2026-12-30' WHERE id=?",task);
        assertError(me.send(me.command(UUID.randomUUID().toString(),"timer",body)),404,"NOT_FOUND");
        when(clock.instant()).thenReturn(at.plusSeconds(90));
        assertThat(me.timer("RESUME",session).get("session").get("taskId")).isEqualTo(start.get("taskId"));
        when(clock.instant()).thenReturn(at.plusMillis(120250));
        var live = me.get("friends");
        assertThat(live.get("taskSeconds").get(task.toString()).asInt()).isEqualTo(93);
        assertThat(live.get("week").get(6).asInt()).isEqualTo(93);
        var theirs = peer.get("friends");
        assertThat(theirs.get("taskSeconds")).isEmpty();
        assertThat(theirs.get("friends").toString()).doesNotContain(task.toString(),"비밀 과제","taskSeconds","taskId");
        assertThat(theirs.get("friends").get(0).get("week").get(6).asInt()).isEqualTo(60);
        jdbc.update("UPDATE personal_tasks SET deleted_at=now() WHERE id=?",task);
        var without = me.ok(command);
        assertThat(without.get("session").get("taskId").isNull()).isTrue();
        assertThat(without.get("taskSeconds")).isEmpty();
        assertThat(me.timer("STOP",session).get("focusSeconds").asLong()).isEqualTo(93);
        assertError(me.send(me.command(UUID.randomUUID().toString(),"timer",body)),404,"NOT_FOUND");
        jdbc.update("DELETE FROM personal_tasks WHERE id=?",task);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_intervals WHERE account_id=? AND task_id IS NULL",
                Integer.class,me.id)).isEqualTo(2);
        assertThat(me.get("me").get("week").get(6).asInt()).isEqualTo(93);
    }

    @Test
    void studyBooksUseTheCapturedPersonalTaskAndSplitAtSeoulMidnight() throws Exception {
        var me = new StudyClient("books-capture");
        var at = Instant.parse("2030-01-01T14:58:00Z");
        when(clock.instant()).thenReturn(at);
        var task = captureFixedTask(createTeamPath(me.browser,me.csrf),me.browser,me.browser);
        String id = task.get("id").asString();
        String source = task.get("source").get("preparationId").asString();
        assertThat(me.ok(me.goal(UUID.randomUUID().toString(),0,"2030-01-01",120,Map.of(id,45)))
                .get("goal").get("minutes").get(id).asInt()).isEqualTo(45);
        assertError(me.send(me.command(UUID.randomUUID().toString(),"timer",
                Map.of("action","START","minutes",5,"taskId",source))),404,"NOT_FOUND");
        me.start(5,id);
        when(clock.instant()).thenReturn(at.plusSeconds(119));
        assertThat(me.get("me").get("taskSeconds").get(id).asInt()).isEqualTo(119);
        when(clock.instant()).thenReturn(at.plusSeconds(300));
        var today = me.get("me");
        assertThat(today.get("session").isNull()).isTrue();
        assertThat(today.get("taskSeconds").get(id).asInt()).isEqualTo(180);
        assertThat(today.get("week").toString()).isEqualTo("[0,0,0,0,0,120,180]");
        me.start(1,id);
        when(clock.instant()).thenReturn(at.plusSeconds(360));
        var unassigned = me.start(1,null);
        assertThat(unassigned.get("session").get("taskId").isNull()).isTrue();
        when(clock.instant()).thenReturn(at.plusSeconds(420));
        var manual = UUID.randomUUID();
        jdbc.update("INSERT INTO personal_tasks(id,owner_id,title,due_at) VALUES (?,?,'다른 과제','2030-01-01 15:00Z')",
                manual, me.id);
        me.start(1,manual.toString());
        when(clock.instant()).thenReturn(at.plusSeconds(480));
        var board = me.get("friends");
        assertThat(board.get("taskSeconds")).hasSize(2);
        assertThat(board.get("taskSeconds").get(id).asInt()).isEqualTo(240);
        assertThat(board.get("taskSeconds").get(manual.toString()).asInt()).isEqualTo(60);
        assertThat(board.get("week").get(6).asInt()).isEqualTo(360);
        assertThat(board.get("focusSeconds").asLong()).isEqualTo(480);
        when(clock.instant()).thenReturn(at.plus(Duration.ofDays(2)));
        assertThat(me.get("me").get("taskSeconds")).isEmpty();
    }

    @Test
    void studyOverlapRequiresBothTimeGrantsAndSkipsUnfinishedTimeOnlyTimersInEitherDirection() throws Exception {
        var me = new StudyClient("books-me");
        var peer = new StudyClient("books-peer");
        var friend = me.friendsWith(peer);
        var at = Instant.parse("2026-12-28T14:56:00Z");
        when(clock.instant()).thenReturn(at);
        me.share("BOTH",friend);
        String one = me.start(25,null).get("session").get("id").asString();
        when(clock.instant()).thenReturn(at.plusSeconds(60));
        String two = peer.start(25,null).get("session").get("id").asString();
        assertThat(peer.overlap().isNull()).isTrue();
        peer.share("STATUS",friend);
        assertThat(me.overlap().isNull() && peer.overlap().isNull()).isTrue();
        when(clock.instant()).thenReturn(at.plusSeconds(90));
        peer.share("BOTH",friend);
        when(clock.instant()).thenReturn(at.plusSeconds(210));
        me.timer("PAUSE",one);
        when(clock.instant()).thenReturn(at.plusSeconds(240));
        me.timer("RESUME",one);
        when(clock.instant()).thenReturn(at.plusSeconds(300));
        peer.timer("PAUSE",two);
        when(clock.instant()).thenReturn(at.plusSeconds(420));
        peer.timer("RESUME",two);
        when(clock.instant()).thenReturn(at.plusSeconds(480));
        var expected = "[null,null,null,null,null,120,120]";
        var unfinished = "[null,null,null,null,null,0,0]";
        assertThat(me.overlap().toString()).isEqualTo(expected);
        assertThat(peer.overlap().toString()).isEqualTo(expected);
        me.share("TIME",friend);
        assertThat(me.overlap().toString()).isEqualTo(unfinished);
        assertThat(peer.overlap().toString()).isEqualTo(unfinished);
        me.timer("STOP",one);
        assertThat(peer.overlap().toString()).isEqualTo(expected);
        peer.share("TIME",friend);
        assertThat(me.overlap().toString()).isEqualTo(unfinished);
        assertThat(peer.overlap().toString()).isEqualTo(unfinished);
        peer.timer("STOP",two);
        assertThat(me.overlap().toString()).isEqualTo(expected);
        me.share("PRIVATE");
        assertThat(me.overlap().isNull() && peer.overlap().isNull()).isTrue();
        me.share("BOTH",friend);
        assertThat(peer.overlap().toString()).isEqualTo("[null,null,null,null,null,null,0]");
        assertThat(me.overlap()).isEqualTo(peer.overlap());
    }

    @Test
    void studyOverlapMergesDuplicateSpansBeforeRoundingAndNeverCountsASharedDateAlone() throws Exception {
        var me = new StudyClient("overlap-union");
        var peer = new StudyClient("overlap-parts");
        var friend = me.friendsWith(peer);
        var at = Instant.parse("2026-12-22T01:00:00Z");
        when(clock.instant()).thenReturn(at);
        me.share("BOTH",friend);
        peer.share("BOTH",friend);
        // 35s + 35s on day one. Repeated rows must not multiply the total.
        for (int repeat=0; repeat<2; repeat++) {
            interval(me.id,at,0,90);
            interval(peer.id,at,0,35);
            interval(peer.id,at,45,80);
        }
        interval(me.id,at,86400,86490);
        interval(peer.id,at,86490,86580);
        interval(me.id,at,518460,518600);
        interval(peer.id,at,518460,518600);
        when(clock.instant()).thenReturn(at.plus(Duration.ofDays(6)));
        assertThat(me.overlap().toString()).isEqualTo("[60,0,0,0,0,0,0]");
        assertThat(peer.overlap()).isEqualTo(me.overlap());
        when(clock.instant()).thenReturn(at.plus(Duration.ofDays(7)));
        assertThat(me.overlap().toString()).isEqualTo("[0,0,0,0,0,120,0]");
    }

    private void interval(UUID account, Instant time, int from, int until) {
        jdbc.update("""
                INSERT INTO study_intervals(id,account_id,timer_id,started_at,ends_at)
                VALUES(gen_random_uuid(),?,gen_random_uuid(),?,?)
                """, account,Timestamp.from(time.plusSeconds(from)),Timestamp.from(time.plusSeconds(until)));
    }

    @Test
    void studyTimerRequiresTheCurrentViewerAndRejectsInvalidOrConcurrentStarts() throws Exception {
        var owner = new StudyClient("study-actor");
        var other = new StudyClient("study-other");
        var timer = "/api/study/timer";
        String key = UUID.randomUUID().toString();
        var command = owner.command(key, "timer", Map.of("action", "START", "minutes", 25));
        assertError(new Browser().get("/api/study/me"), 401, "AUTH_REQUIRED");
        assertError(owner.browser.get("/api/study/friends"), 401, "AUTH_REQUIRED");
        assertError(other.send(HttpRequest.newBuilder(app("/api/study/me"))
                .header("X-Expected-Account", owner.id.toString()).build()), 401, "AUTH_REQUIRED");
        assertError(owner.browser.postWithKey(timer, key, null, "{}"), 403, "CSRF_INVALID");
        assertError(owner.browser.postWithKey(timer, key, owner.csrf, "{}"), 401, "AUTH_REQUIRED");
        for (Object invalid : List.of(-1, 0, 181, 1.1, 12345678900L, "5", true)) {
            assertError(owner.send(owner.command(key, "timer", Map.of("action", "START", "minutes", invalid))),
                    400, "VALIDATION_FAILED");
        }
        assertError(owner.send(owner.command(key, "timer", Map.of("action", "START", "minutes", 1, "owner", other.id))),
                400, "VALIDATION_FAILED");
        var left = owner.browser.client.sendAsync(command, HttpResponse.BodyHandlers.ofString());
        var right = owner.browser.client.sendAsync(command, HttpResponse.BodyHandlers.ofString());
        assertThat(left.join().statusCode()).as(left.join().body()).isEqualTo(200);
        assertThat(right.join().statusCode()).isEqualTo(200);
        var started = json.readTree(left.join().body()).path("session");
        assertThat(started.path("id")).isEqualTo(json.readTree(right.join().body()).path("session").path("id"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_intervals WHERE account_id = ?", Integer.class, owner.id)).isOne();
        assertError(owner.send(owner.command(key, "timer", Map.of("action", "START", "minutes", 15))),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertError(owner.send(owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "START", "minutes", 25))),
                409, "VERSION_CONFLICT");
        assertError(other.send(other.command(key, "timer", Map.of("action", "STOP", "sessionId", started.get("id").asString()))),
                409, "VERSION_CONFLICT");
        assertThat(other.get("me").get("session").isNull()).isTrue();
        assertThat(owner.get("me").get("session").get("id")).isEqualTo(started.get("id"));
    }

    @Test
    void studyTimerSplitsAtSeoulMidnightAndCreditsOnlyRunningTimeThroughDeadline() throws Exception {
        var owner = new StudyClient("study-midnight");
        Instant start = Instant.parse("2026-12-28T14:55:00Z");
        when(clock.instant()).thenReturn(start);
        var command = owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "START", "minutes", 25));
        var initial = owner.ok(command);
        assertThat(initial.get("date").asString()).isEqualTo("2026-12-28");
        assertThat(initial.get("focusSeconds").asLong()).isZero();
        var id = initial.get("session").get("id").asString();
        when(clock.instant()).thenReturn(start.minusMillis(1));
        assertThat(owner.get("me").get("session").get("remainingSeconds").asInt()).isEqualTo(25 * 60);
        when(clock.instant()).thenReturn(start.plusSeconds(420));
        var paused = owner.timer("PAUSE", id);
        assertThat(paused.get("session").get("remainingSeconds").asInt()).isEqualTo(18 * 60);
        assertThat(paused.get("date").asString()).isEqualTo("2026-12-29");
        assertThat(paused.get("week").toString()).isEqualTo("[0,0,0,0,0,300,120]");
        assertThat(paused.get("focusSeconds").asLong()).isEqualTo(420);
        when(clock.instant()).thenReturn(start.plusSeconds(600));
        var replay = owner.ok(command);
        assertThat(replay.get("week")).isEqualTo(paused.get("week"));
        assertThat(replay.get("focusSeconds").asLong()).isEqualTo(420);
        assertThat(replay.get("session").get("paused").asBoolean()).isTrue();
        owner.timer("RESUME", id);
        when(clock.instant()).thenReturn(start.plusSeconds(780));
        var stop = owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "STOP", "sessionId", id));
        assertThat(owner.ok(stop).get("week").toString()).isEqualTo("[0,0,0,0,0,300,300]");
        assertThat(owner.ok(stop).get("session").isNull()).isTrue();
        var other = owner.ok(owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "START", "minutes", 1)));
        assertThat(owner.ok(stop).get("session")).isEqualTo(other.get("session"));
        when(clock.instant()).thenReturn(start.plusSeconds(3600));
        var expired = owner.get("me");
        assertThat(expired.get("week").toString()).isEqualTo("[0,0,0,0,0,300,360]");
        assertThat(expired.get("focusSeconds").asLong()).isEqualTo(660);
        assertThat(expired.get("session").isNull()).isTrue();
        when(clock.instant()).thenReturn(start.plus(Duration.ofDays(8)));
        assertThat(owner.get("me").get("week").toString()).isEqualTo("[0,0,0,0,0,0,0]");
        assertThat(owner.get("friends").get("focusSeconds").asLong()).isEqualTo(660);
    }

    @Test
    void studySharingRequiresAcceptedFriendshipAndNeverBackfillsOrResurrectsGrants() throws Exception {
        var owner = new StudyClient("study-sender");
        var peer = new StudyClient("study-recipient");
        var outside = new StudyClient("study-outsider");
        var path = "/api/friends";
        var body = json.writeValueAsString(Map.of("accountId", peer.id));
        assertThat(owner.browser.write(path, "POST", owner.csrf, body).statusCode()).isEqualTo(204);
        var friend = friendEntryItems(peer.browser).get(0).path("id").asString();
        var key = UUID.randomUUID().toString();
        var off = Map.of("mode", "PRIVATE", "friendIds", List.of());
        var data = Map.of("mode", "BOTH", "friendIds", List.of(friend), "expected", off);
        var grant = owner.command(key, "sharing", data);
        assertError(owner.send(grant), 404, "NOT_FOUND");
        assertThat(peer.get("friends").path("friends")).isEmpty();
        assertThat(peer.browser.write(path + "/" + friend + "/accept", "POST", peer.csrf, null).statusCode()).isEqualTo(204);
        assertThat(owner.browser.write(path + "/" + friend, "PATCH", owner.csrf, "{\"note\":\"나만 보는 메모\"}").statusCode()).isEqualTo(204);
        assertError(outside.send(outside.command(key, "sharing", data)), 404, "NOT_FOUND");
        assertThat(outside.get("friends").path("friends")).isEmpty();
        for (var invalid : List.of(Map.of("mode","BOTH","friendIds",List.of(friend)),
                Map.of("mode","BOTH","friendIds",List.of(), "expected", off),
                Map.of("mode","PRIVATE","friendIds",List.of(friend), "expected", off),
                Map.of("mode","TIME","friendIds",List.of(friend,friend), "expected", off))) {
            assertError(owner.send(owner.command(key, "sharing", invalid)), 400, "VALIDATION_FAILED");
        }
        var start = Instant.parse("2026-12-28T10:00:00Z");
        when(clock.instant()).thenReturn(start);
        var session = owner.ok(owner.command(key, "timer", Map.of("action","START", "minutes", 25))).get("session");
        var id = session.get("id").asString();
        var hidden = peer.get("friends").get("friends").get(0);
        assertThat(hidden.get("mode").asString()).isEqualTo("PRIVATE");
        assertThat(hidden.get("week").isNull() && hidden.get("status").isNull()).isTrue();
        assertThat(hidden.toString()).doesNotContain("나만 보는 메모", id, owner.id.toString());
        var previous = owner.share("STATUS", friend).get("sharing");
        when(clock.instant()).thenReturn(start.plusSeconds(420));
        var status = peer.get("friends").get("friends").get(0);
        assertThat(status.get("status").asString()).isEqualTo("FOCUS");
        assertThat(status.get("week").isNull() && status.get("elapsedSeconds").isNull()).isTrue();
        assertError(owner.send(grant), 409, "VERSION_CONFLICT");
        var acceptedGrant = owner.command(key, "sharing", Map.of("mode", "BOTH", "friendIds", List.of(friend), "expected", previous));
        var shared = owner.ok(acceptedGrant);
        assertThat(shared.get("friends").get(0).get("note").asString()).isEqualTo("나만 보는 메모");
        assertThat(shared.get("sharing").get("friendIds").get(0).asString()).isEqualTo(friend);
        when(clock.instant()).thenReturn(start.plusSeconds(420).minusMillis(1));
        var simultaneousRead = peer.get("friends").get("friends").get(0);
        assertThat(simultaneousRead.get("week").get(6).asInt()).isZero();
        assertThat(simultaneousRead.get("elapsedSeconds").asInt()).isZero();
        when(clock.instant()).thenReturn(start.plusSeconds(570));
        var exposed = peer.get("friends").get("friends").get(0);
        assertThat(exposed.get("week").toString()).isEqualTo("[null,null,null,null,null,null,120]");
        assertThat(exposed.get("elapsedSeconds").asInt()).isEqualTo(120);
        assertThat(exposed.toString()).doesNotContain("나만 보는 메모", id, owner.id.toString(), "focusSeconds");
        assertThat(peer.get("friends").get("focusSeconds").asLong()).isZero();
        assertThat(owner.get("me").get("focusSeconds").asLong()).isEqualTo(570);
        owner.timer("PAUSE", id);
        assertThat(peer.get("friends").get("friends").get(0).get("status").asString()).isEqualTo("BREAK");
        owner.share("TIME", friend);
        var timeOnly = peer.get("friends").get("friends").get(0);
        assertThat(timeOnly.get("week").get(6).asInt()).isZero();
        assertThat(timeOnly.get("status").isNull() && timeOnly.get("elapsedSeconds").isNull()).isTrue();
        owner.timer("STOP", id);
        assertThat(peer.get("friends").get("friends").get(0).get("week").get(6).asInt()).isEqualTo(120);
        owner.share("PRIVATE");
        assertThat(owner.ok(acceptedGrant).get("sharing").get("mode").asString()).isEqualTo("PRIVATE");
        assertError(owner.send(owner.command(UUID.randomUUID().toString(), "sharing", Map.of(
                "mode", "BOTH", "friendIds", List.of(friend), "expected", previous))), 409, "VERSION_CONFLICT");
        assertThat(peer.get("friends").get("friends").get(0).get("week").isNull()).isTrue();
        owner.share("BOTH", friend);
        assertThat(peer.get("friends").get("friends").get(0).get("week").get(6).asInt()).isZero();
        assertThat(peer.browser.write(path + "/" + friend + "?accepted=true", "DELETE", peer.csrf, null).statusCode()).isEqualTo(204);
        assertThat(owner.get("friends").get("friends")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_shares WHERE account_id = ?", Integer.class, owner.id)).isZero();
        assertThat(owner.browser.write(path, "POST", owner.csrf, body).statusCode()).isEqualTo(204);
        var again = friendEntryItems(peer.browser).get(0).path("id").asString();
        assertThat(peer.browser.write(path + "/" + again + "/accept", "POST", peer.csrf, null).statusCode()).isEqualTo(204);
        assertThat(peer.get("friends").get("friends").get(0).get("mode").asString()).isEqualTo("PRIVATE");
        assertError(owner.send(owner.command(UUID.randomUUID().toString(), "sharing", data)), 404, "NOT_FOUND");
    }

    @Test
    void studySharesKeepSeparateStartTimesAndDirectionsAcrossDaysAndAccountDeletion() throws Exception {
        var owner = new StudyClient("study-owner");
        var early = new StudyClient("study-early");
        var late = new StudyClient("study-late");
        var ids = new java.util.ArrayList<String>();
        for (var peer : List.of(early, late)) {
            var body = json.writeValueAsString(Map.of("accountId", peer.id));
            assertThat(owner.browser.write("/api/friends", "POST", owner.csrf, body).statusCode()).isEqualTo(204);
            var id = friendEntryItems(peer.browser).get(0).get("id").asString();
            ids.add(id);
            assertThat(peer.browser.write("/api/friends/" + id + "/accept", "POST", peer.csrf, null).statusCode()).isEqualTo(204);
        }
        var start = Instant.parse("2026-12-28T14:50:00Z");
        when(clock.instant()).thenReturn(start);
        var first = owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "START", "minutes", 25));
        var second = owner.command(UUID.randomUUID().toString(), "timer", Map.of("action", "START", "minutes", 25));
        var left = owner.browser.client.sendAsync(first, HttpResponse.BodyHandlers.ofString());
        var right = owner.browser.client.sendAsync(second, HttpResponse.BodyHandlers.ofString());
        assertThat(List.of(left.join().statusCode(), right.join().statusCode())).containsExactlyInAnyOrder(200, 409);
        when(clock.instant()).thenReturn(start.plusSeconds(60));
        owner.share("TIME", ids.getFirst());
        early.share("STATUS", ids.getFirst());
        when(clock.instant()).thenReturn(start.plusSeconds(480));
        owner.share("TIME", ids.getLast(), ids.getFirst());
        assertThat(early.get("friends").get("friends").get(0).get("week").get(6).asInt()).isZero();
        when(clock.instant()).thenReturn(start.plusSeconds(1510));
        var a = early.get("friends");
        var b = late.get("friends");
        assertThat(a.get("friends").get(0).get("week").toString()).isEqualTo("[null,null,null,null,null,540,900]");
        assertThat(b.get("friends").get(0).get("week").toString()).isEqualTo("[null,null,null,null,null,120,900]");
        assertThat(a.get("sharing").get("mode").asString()).isEqualTo("STATUS");
        assertThat(b.get("sharing").get("mode").asString()).isEqualTo("PRIVATE");
        owner.share("BOTH", ids.getLast());
        assertThat(early.get("friends").get("friends").get(0).get("week").isNull()).isTrue();
        var retained = late.get("friends").get("friends").get(0);
        assertThat(retained.get("status").asString()).isEqualTo("IDLE");
        assertThat(retained.get("week").get(5).asInt()).isEqualTo(120);
        jdbc.update("UPDATE accounts SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", owner.id);
        assertThat(early.get("friends").get("friends")).isEmpty();
        assertThat(late.get("friends").get("friends")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_intervals WHERE account_id = ?", Integer.class, owner.id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_timers WHERE account_id = ?", Integer.class, owner.id)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_shares WHERE account_id IN (?, ?)", Integer.class, owner.id, early.id)).isZero();
    }

    @Test
    void friendEntryMatchesTheCurrentSessionAndListWithoutReadingMessagesOrCheers() throws Exception {
        var sender = signIn("friend-entry-sender", "민지");
        var recipient = signIn("friend-entry-recipient", "다온");
        var other = signIn("friend-entry-other", "가람");
        var now = Instant.now();
        when(clock.instant()).thenReturn(now);
        String a = csrfToken(sender), b = csrfToken(recipient);
        assertThat(friendEntryItems(recipient)).isEmpty();
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write("/api/friends", "POST", a, request).statusCode()).isEqualTo(204);
        var pending = friendEntryItems(recipient).get(0);
        assertThat(pending.path("status").asString()).isEqualTo("RECEIVED");
        assertThat(pending.get("unreadMessages").asLong()).isZero();
        assertThat(pending.hasNonNull("unreadThrough")).isFalse();
        assertThat(friendEntryItems(sender).get(0).path("status").asString()).isEqualTo("SENT");
        assertThat(friendEntryItems(other)).isEmpty();
        String friend = "/api/friends/" + pending.path("id").asString();
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(sender.write(friend, "PATCH", a, "{\"note\":\"민지 메모\"}").statusCode()).isEqualTo(204);
        assertThat(recipient.write(friend, "PATCH", b, "{\"note\":\"다온 메모\"}").statusCode()).isEqualTo(204);
        assertThat(sender.postWithKey(friend + "/chat", UUID.randomUUID().toString(), a,
                "{\"body\":\"안녕\"}").statusCode()).isEqualTo(204);
        assertThat(sender.postWithKey(friend + "/cheers", UUID.randomUUID().toString(), a,
                "{\"phrase\":\"CHEER\"}").statusCode()).isEqualTo(204);
        var before = json.readTree(recipient.get("/api/interactions").body()).path("items");
        assertThat(unreadInteractions(recipient)).isEqualTo(2);
        assertThat(friendEntryItems(sender).get(0).path("note").asString()).isEqualTo("민지 메모");
        var mine = friendEntryItems(recipient).get(0);
        assertThat(mine.path("note").asString()).isEqualTo("다온 메모");
        assertThat(mine.path("status").asString()).isEqualTo("FRIEND");
        assertThat(mine.path("displayName").asString()).isEqualTo("민지");
        assertThat(mine.get("unreadMessages").asLong()).isOne(); // A cheer is not a second message.
        assertThat(mine.hasNonNull("unreadThrough")).isTrue();
        assertThat(json.readTree(recipient.get("/api/interactions").body()).path("items")).isEqualTo(before);
        assertThat(unreadInteractions(recipient)).isEqualTo(2);

        when(clock.instant()).thenReturn(now.plusSeconds(1));
        var otherId = accountId(other);
        String second = json.writeValueAsString(Map.of("accountId", otherId));
        assertThat(recipient.write("/api/friends", "POST", b, second).statusCode()).isEqualTo(204);
        var both = friendEntryItems(recipient);
        assertThat(both).hasSize(2);
        assertThat(both.get(0).path("displayName").asString()).isEqualTo("가람");
        assertThat(both.get(1)).isEqualTo(mine);
        jdbc.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", otherId);
        assertError(other.get("/api/friends/entry"), 401, "AUTH_REQUIRED");
        assertThat(friendEntryItems(recipient)).hasSize(1);
        assertThat(recipient.write(friend + "?accepted=true", "DELETE", b, null).statusCode()).isEqualTo(204);
        assertThat(friendEntryItems(recipient)).isEmpty();
    }

    private JsonNode friendEntryItems(Browser browser) throws Exception {
        var response = browser.get("/api/friends/entry");
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        var entry = json.readTree(response.body());
        var me = json.readTree(browser.get("/api/me").body());
        var friends = json.readTree(browser.get("/api/friends").body());
        assertThat(entry.path("account")).isEqualTo(me);
        assertThat(entry.path("viewer")).isEqualTo(me.path("id")).isEqualTo(friends.path("viewer"));
        assertThat(entry.path("items")).isEqualTo(friends.path("items"));
        return entry.path("items");
    }

    @Test
    void friendRequestAndAcceptanceFollowTheRelationshipAndUnreadCount() throws Exception {
        var sender = signIn("notify-friend-from", "민지");
        var recipient = signIn("notify-friend-to", "다온");
        var other = signIn("notify-friend-other", "가람");
        String a = csrfToken(sender), b = csrfToken(recipient), c = csrfToken(other);
        var from = registerPush(sender, a, pushBody("https://push.example.test/friends-from"));
        var to = registerPush(recipient, b, pushBody("https://push.example.test/friends-to"));
        String path = "/api/friends";
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write(path, "POST", a, request).statusCode()).isEqualTo(204);
        assertError(sender.write(path, "POST", a, request), 409, "VERSION_CONFLICT");
        var items = json.readTree(recipient.get("/api/interactions").body()).path("items");
        assertThat(items.size()).isOne();
        var alert = items.get(0);
        assertThat(alert.path("kind").asString()).isEqualTo("FRIEND_REQUEST");
        assertThat(alert.path("label").asString()).isEqualTo("민지");
        String id = alert.path("scopeId").asString();
        String friend = path + "/" + id;
        String read = "/api/interactions/" + alert.path("id").asString() + "/read/" + alert.path("eventId").asString();
        assertThat(unreadInteractions(sender)).isZero();
        assertThat(unreadInteractions(recipient)).isOne();
        assertThat(unreadInteractions(other)).isZero();
        assertThat(jdbc.queryForList("SELECT subscription_id FROM interaction_push WHERE event_id=? AND pending",
                UUID.class, UUID.fromString(id))).containsExactly(to);
        assertError(other.write(read, "POST", c, null), 404, "NOT_FOUND");
        assertThat(recipient.write(read, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isZero();
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        assertError(recipient.write(read, "POST", b, null), 404, "NOT_FOUND");
        assertThat(unreadInteractions(recipient)).isZero();
        assertThat(unreadInteractions(sender)).isOne();
        assertThat(sender.get("/api/interactions").body()).contains("FRIEND_ACCEPTED", "다온").doesNotContain("FRIEND_REQUEST");
        assertThat(jdbc.queryForList("SELECT subscription_id FROM interaction_push WHERE event_id=? AND pending",
                UUID.class, UUID.fromString(id))).containsExactly(from);
        assertThat(recipient.write(friend + "?accepted=true", "DELETE", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(sender)).isZero();
        assertThat(jdbc.queryForList("SELECT 1 FROM interaction_push WHERE event_id=?", UUID.fromString(id))).isEmpty();
        for (boolean cancel : List.of(true, false)) {
            assertThat(sender.write(path, "POST", a, request).statusCode()).isEqualTo(204);
            String next = json.readTree(recipient.get(path).body()).path("items").get(0).path("id").asString();
            assertThat(unreadInteractions(recipient)).isOne();
            var actor = cancel ? sender : recipient;
            assertThat(actor.write(path + "/" + next + "?accepted=false", "DELETE", cancel ? a : b, null).statusCode()).isEqualTo(204);
            assertThat(unreadInteractions(recipient)).isZero();
            assertThat(unreadInteractions(sender)).isZero();
            assertThat(jdbc.queryForList("SELECT 1 FROM interaction_push WHERE event_id=?", UUID.fromString(next))).isEmpty();
        }
    }

    @Test
    void chatReadOnlyAcknowledgesTheVisibleRecipientsLatestMessage() throws Exception {
        var sender = signIn("chat-read-from", "한솔");
        var recipient = signIn("chat-read-to", "예림");
        var outsider = signIn("chat-read-unrelated", "한별");
        var a = csrfToken(sender);
        var b = csrfToken(recipient);
        var c = csrfToken(outsider);
        var device = registerPush(recipient, b, pushBody("https://push.example.test/read-chat"));
        String path = "/api/friends";
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write(path, "POST", a, request).statusCode()).isEqualTo(204);
        String id = json.readTree(recipient.get(path).body()).path("items").get(0).path("id").asString();
        String friend = path + "/" + id;
        String read = "/api/interactions/read-chat/";
        assertThat(recipient.write(read + id, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isOne(); // The request is not a chat message.
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        String chat = friend + "/chat";
        String message = "{\"body\":\"대화\"}";
        assertThat(sender.postWithKey(chat, UUID.randomUUID().toString(), a, message).statusCode()).isEqualTo(204);
        String first = json.readTree(recipient.get(chat).body()).path("items").get(0).path("id").asString();
        assertThat(sender.postWithKey(chat, UUID.randomUUID().toString(), a, message).statusCode()).isEqualTo(204);
        String latest = json.readTree(recipient.get(chat).body()).path("items").get(0).path("id").asString();
        assertFriendUnread(recipient, 2, latest);
        assertFriendUnread(sender, 0, null);
        assertError(recipient.write(read + latest, "POST", null, null), 403, "CSRF_INVALID");
        assertThat(recipient.write(read + first, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(outsider.write(read + latest, "POST", c, null).statusCode()).isEqualTo(204);
        assertThat(sender.write(read + latest, "POST", a, null).statusCode()).isEqualTo(204);
        assertFriendUnread(recipient, 1, latest);
        assertThat(unreadInteractions(recipient)).isOne();
        String pending = "SELECT pending FROM interaction_push WHERE subscription_id=? AND event_id=?";
        assertThat(jdbc.queryForObject(pending, Boolean.class, device, UUID.fromString(latest))).isTrue();
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(recipient.write(read + latest, "POST", b, null).statusCode()).isEqualTo(204);
        }
        assertThat(unreadInteractions(recipient)).isZero();
        assertThat(jdbc.queryForObject(pending, Boolean.class, device, UUID.fromString(latest))).isFalse();
        assertThat(unreadInteractions(sender)).isOne(); // The separate acceptance notification is unchanged.
        assertFriendUnread(recipient, 0, null);
        assertThat(jdbc.queryForList("""
                SELECT actor_id FROM write_requests WHERE operation='readFriendChat' AND request_key=?
                """, UUID.class, UUID.fromString(latest))).containsExactly(accountId(recipient));
    }

    private void assertFriendUnread(Browser viewer, long count, String latest) throws Exception {
        var items = friendEntryItems(viewer);
        assertThat(items).hasSize(1);
        var friend = items.get(0);
        assertThat(friend.get("unreadMessages").asLong()).isEqualTo(count);
        if (latest == null) assertThat(friend.hasNonNull("unreadThrough")).isFalse();
        else assertThat(friend.get("unreadThrough").asString()).isEqualTo(latest);
    }

    @Test
    void friendUnreadIsDirectionalAndIndependentOfInboxAndReceiptOrder() throws Exception {
        var sender = signIn("badge-from", "지우");
        var recipient = signIn("badge-to", "민서");
        String a = csrfToken(sender), b = csrfToken(recipient);
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write("/api/friends", "POST", a, request).statusCode()).isEqualTo(204);
        String friend = "/api/friends/" + friendEntryItems(recipient).get(0).get("id").asString();
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        String chat = friend + "/chat", text = "{\"body\":\"메시지\"}";
        String key = UUID.randomUUID().toString();
        String first = sender.postWithKey(chat, key, a, text).headers().firstValue("X-Chat-Message").orElseThrow();
        assertThat(sender.postWithKey(chat, key, a, text).statusCode()).isEqualTo(204);
        String reply = recipient.postWithKey(chat, UUID.randomUUID().toString(), b, text)
                .headers().firstValue("X-Chat-Message").orElseThrow();
        String second = sender.postWithKey(chat, UUID.randomUUID().toString(), a, text)
                .headers().firstValue("X-Chat-Message").orElseThrow();
        assertFriendUnread(sender, 1, reply);
        assertFriendUnread(recipient, 2, second);
        var notification = json.readTree(recipient.get("/api/interactions").body()).get("items").get(0);
        String mark = "/api/interactions/" + notification.get("id").asString() + "/read/" + second;
        assertThat(recipient.write(mark, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isZero();
        assertFriendUnread(recipient, 2, second);
        var otherDevice = signIn("badge-to", "민서");
        String read = "/api/interactions/read-chat/";
        assertThat(otherDevice.write(read + second, "POST", csrfToken(otherDevice), null).statusCode()).isEqualTo(204);
        String third = sender.postWithKey(chat, UUID.randomUUID().toString(), a, text)
                .headers().firstValue("X-Chat-Message").orElseThrow();
        assertThat(recipient.write(read + first, "POST", b, null).statusCode()).isEqualTo(204);
        assertFriendUnread(recipient, 1, third);
        assertFriendUnread(otherDevice, 1, third);
        assertFriendUnread(sender, 1, reply);
        assertThat(recipient.write(friend + "?accepted=true", "DELETE", b, null).statusCode()).isEqualTo(204);
        assertThat(recipient.write(read + third, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(friendEntryItems(otherDevice)).isEmpty();
        assertThat(jdbc.queryForList("""
                SELECT actor_id FROM write_requests WHERE operation='readFriendChat' AND request_key=?
                """, UUID.class, UUID.fromString(third))).isEmpty();
    }

    @Test
    void upgradeCountsOnlyOneLegacyUnreadThenAllNewMessages() throws Exception {
        var sender = signIn("upgrade-from", "지우");
        var recipient = signIn("upgrade-to", "민서");
        var from = accountId(sender);
        var to = accountId(recipient);
        UUID room = UUID.randomUUID(), newest = UUID.randomUUID();
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at,accepted_at) VALUES (?,?,?,now(),now())",
                room, from, to);
        // Simulate the previous version's writes with just one inbox notification per direction.
        jdbc.update("""
                INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at) VALUES
                    (gen_random_uuid(),?,?,'older',now()), (?, ?,?,'newer',now()),
                    (gen_random_uuid(),?,?,'reply',now())
                """, room, from, newest, room, from, room, to);
        jdbc.update("UPDATE interaction_inbox SET read_at=now() WHERE account_id=? AND scope_id=?", from, room);
        assertFriendUnread(sender, 0, null);
        assertFriendUnread(recipient, 1, newest.toString());
        String chat = "/api/friends/" + room + "/chat", text = "{\"body\":\"새 메시지\"}";
        String received = sender.postWithKey(chat, UUID.randomUUID().toString(), csrfToken(sender), text)
                .headers().firstValue("X-Chat-Message").orElseThrow();
        String reply = recipient.postWithKey(chat, UUID.randomUUID().toString(), csrfToken(recipient), text)
                .headers().firstValue("X-Chat-Message").orElseThrow();
        assertFriendUnread(recipient, 2, received);
        assertFriendUnread(sender, 1, reply);
    }

    @Test
    void openingALegacyNotificationDoesNotAcknowledgeTheMessage() throws Exception {
        var sender = signIn("legacy-from", "지우");
        var recipient = signIn("legacy-to", "민서");
        UUID room = UUID.randomUUID(), old = UUID.randomUUID();
        var from = accountId(sender);
        jdbc.update("INSERT INTO friendships(id,sender,recipient,created_at,accepted_at) VALUES (?,?,?,now(),now())",
                room, from, accountId(recipient));
        jdbc.update("""
                INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                VALUES (?, ?,?,'legacy',now())
                """, old, room, from);
        var notification = json.readTree(recipient.get("/api/interactions").body()).get("items").get(0);
        String mark = "/api/interactions/" + notification.get("id").asString() + "/read/" + old;
        var token = csrfToken(recipient);
        assertThat(recipient.write(mark, "POST", token, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isZero();
        assertFriendUnread(recipient, 1, old.toString());
        String chat = "/api/friends/" + room + "/chat";
        String latest = sender.postWithKey(chat, UUID.randomUUID().toString(), csrfToken(sender),
                "{\"body\":\"이번 주 독서 모임\"}").headers().firstValue("X-Chat-Message").orElseThrow();
        assertFriendUnread(recipient, 2, latest);
        assertError(recipient.write(mark, "POST", token, null), 404, "NOT_FOUND");
        assertThat(recipient.write("/api/interactions/read-chat/" + old, "POST", token, null).statusCode()).isEqualTo(204);
        assertFriendUnread(recipient, 1, latest);
        assertThat(unreadInteractions(recipient)).isOne();
    }

    @Test
    void friendCheersRequireAConfirmedFriendAndQueueOnlyTheRecipientsDevicesOnce() throws Exception {
        var sender = signIn("friend-cheer-from", "여름");
        var recipient = signIn("friend-cheer-to", "겨울");
        var outsider = signIn("friend-cheer-other", "봄");
        String a = csrfToken(sender), b = csrfToken(recipient), c = csrfToken(outsider);
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write("/api/friends", "POST", a, request).statusCode()).isEqualTo(204);
        String id = json.readTree(recipient.get("/api/friends").body()).path("items").get(0).path("id").asString();
        String friend = "/api/friends/" + id, cheers = friend + "/cheers";
        String key = UUID.randomUUID().toString(), cheer = "{\"phrase\":\"CHEER\"}";
        assertError(sender.postWithKey(cheers, key, a, cheer), 404, "NOT_FOUND");
        assertError(recipient.postWithKey(cheers, key, b, cheer), 404, "NOT_FOUND");
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(sender.write(friend, "PATCH", a, "{\"note\":\"친구 비공개 메모\"}").statusCode()).isEqualTo(204);
        registerPush(sender, a, pushBody("https://push.example.test/friend-cheer-sender"));
        registerPush(outsider, c, pushBody("https://push.example.test/friend-cheer-unrelated"));
        var phone = registerPush(recipient, b, pushBody("https://push.example.test/friend-cheer-phone"));
        var tablet = registerPush(recipient, b, pushBody("https://push.example.test/friend-cheer-tablet"));
        assertError(new Browser().postWithKey(cheers, key, null, cheer), 401, "AUTH_REQUIRED");
        assertError(outsider.postWithKey(cheers, key, c, cheer), 404, "NOT_FOUND");
        assertError(sender.postWithKey(cheers, key, null, cheer), 403, "CSRF_INVALID");
        assertError(sender.postWithKey(cheers, null, a, cheer), 400, "VALIDATION_FAILED");
        for (String invalid : List.of("{}", "{\"phrase\":null}", "{\"phrase\":1}", "{\"phrase\":\"응원해요\"}",
                "{\"phrase\":\"OTHER\"}", "{\"phrase\":\"CHEER\",\"body\":\"임의 문구\"}")) {
            assertError(sender.postWithKey(cheers, key, a, invalid), 400, "VALIDATION_FAILED");
        }
        assertThat(unreadInteractions(recipient)).isZero();
        var first = sender.postWithKeyAsync(cheers, key, a, cheer);
        var retry = sender.postWithKeyAsync(cheers, key, a, cheer);
        assertThat(first.join().statusCode()).isEqualTo(204);
        assertThat(retry.join().statusCode()).isEqualTo(204);
        assertError(sender.postWithKey(cheers, key, a, "{\"phrase\":\"CONGRATS\"}"), 409, "IDEMPOTENCY_KEY_REUSED");
        var response = recipient.get("/api/interactions");
        assertPrivateNoStore(response);
        assertThat(response.body()).doesNotContain("친구 비공개 메모");
        var items = json.readTree(response.body()).path("items");
        assertThat(items).hasSize(1);
        var item = friendActivity(items, "CHEER");
        assertThat(item.path("scopeId").asString()).isEqualTo(id);
        assertThat(item.path("label").asString()).isEqualTo("여름");
        assertThat(item.hasNonNull("teamId")).isFalse();
        assertThat(item.path("unread").asBoolean()).isTrue();
        assertThat(unreadInteractions(recipient)).isOne();
        assertThat(unreadInteractions(sender)).isOne(); // Only FRIEND_ACCEPTED.
        assertThat(unreadInteractions(outsider)).isZero();
        for (var party : List.of(sender, recipient)) {
            assertThat(json.readTree(party.get(friend + "/chat").body()).path("items")).isEmpty();
        }
        String read = interactionReadPath(item);
        assertError(outsider.write(read, "POST", c, null), 404, "NOT_FOUND");
        assertError(sender.write(read, "POST", a, null), 404, "NOT_FOUND");
        assertThat(recipient.write("/api/interactions/read-chat/" + item.path("eventId").asString(), "POST", b, null)
                .statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isOne();
        assertThat(pendingDevices(item)).containsExactlyInAnyOrder(phone, tablet);
        assertThat(recipient.write(read, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(sender.postWithKey(cheers, key, a, cheer).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isZero();
        assertThat(pendingDevices(item)).isEmpty();
        var afterRetry = friendActivity(json.readTree(recipient.get("/api/interactions").body()).path("items"), "CHEER");
        assertThat(afterRetry.path("eventId")).isEqualTo(item.path("eventId"));
        assertThat(afterRetry.path("unread").asBoolean()).isFalse();
    }

    @Test
    void friendCheersRefreshByPhraseSeparatelyFromChatAndTeamInvitationsUntilUnfriended() throws Exception {
        var sender = signIn("friend-cheer-isolation-from", "하늘");
        var recipient = signIn("friend-cheer-isolation-to", "바다");
        String a = csrfToken(sender), b = csrfToken(recipient);
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write("/api/friends", "POST", a, request).statusCode()).isEqualTo(204);
        String id = json.readTree(recipient.get("/api/friends").body()).path("items").get(0).path("id").asString();
        String friend = "/api/friends/" + id, cheers = friend + "/cheers";
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        var device = registerPush(recipient, b, pushBody("https://push.example.test/friend-cheer-isolation"));
        // Ordinary chat text identical to a legacy cheer must stay a chat message.
        assertThat(sender.postWithKey(friend + "/chat", UUID.randomUUID().toString(), a,
                "{\"body\":\"✨ 응원해요\"}").statusCode()).isEqualTo(204);
        for (String phrase : List.of("CHEER", "CONGRATS")) {
            assertThat(sender.postWithKey(cheers, UUID.randomUUID().toString(), a,
                    "{\"phrase\":\"" + phrase + "\"}").statusCode()).isEqualTo(204);
        }
        var before = json.readTree(recipient.get("/api/interactions").body()).path("items");
        assertThat(before).hasSize(3);
        assertThat(unreadInteractions(recipient)).isEqualTo(3);
        var chat = friendActivity(before, null);
        var old = friendActivity(before, "CHEER");
        var congrats = friendActivity(before, "CONGRATS");
        for (var item : List.of(chat, old, congrats)) {
            assertThat(item.path("scopeId").asString()).isEqualTo(id);
            assertThat(item.path("label").asString()).isEqualTo("하늘");
            assertThat(pendingDevices(item)).containsExactly(device);
        }
        String chatRead = "/api/interactions/read-chat/" + chat.path("eventId").asString();
        assertThat(recipient.write(chatRead, "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isEqualTo(2);
        assertThat(pendingDevices(chat)).isEmpty();
        assertThat(pendingDevices(old)).containsExactly(device);
        String key = UUID.randomUUID().toString(), cheer = "{\"phrase\":\"CHEER\"}";
        assertThat(sender.postWithKey(cheers, key, a, cheer).statusCode()).isEqualTo(204);
        var latest = json.readTree(recipient.get("/api/interactions").body()).path("items");
        assertThat(latest).hasSize(3);
        var refreshed = friendActivity(latest, "CHEER");
        assertThat(refreshed.path("id")).isEqualTo(old.path("id"));
        assertThat(refreshed.path("eventId")).isNotEqualTo(old.path("eventId"));
        assertThat(friendActivity(latest, "CONGRATS")).isEqualTo(congrats);
        assertThat(friendActivity(latest, null).path("unread").asBoolean()).isFalse();
        assertError(recipient.write(interactionReadPath(old), "POST", b, null), 404, "NOT_FOUND");
        assertThat(pendingDevices(old)).isEmpty();
        assertThat(pendingDevices(refreshed)).containsExactly(device);
        assertThat(unreadInteractions(recipient)).isEqualTo(2);
        String team = createTeamPath(sender, a);
        assertThat(sender.postWithKey(team + "/friend-invitations", UUID.randomUUID().toString(), a,
                "{\"friendshipId\":\"" + id + "\",\"replacing\":null}").statusCode()).isEqualTo(204);
        var afterInvite = json.readTree(recipient.get("/api/interactions").body()).path("items");
        assertThat(afterInvite).hasSize(3);
        var invitation = friendActivity(afterInvite, null);
        assertThat(invitation.path("eventId")).isEqualTo(json.readTree(sender.get(team).body()).path("activeInvitationId"));
        assertThat(unreadInteractions(recipient)).isEqualTo(3);
        assertThat(recipient.write(interactionReadPath(refreshed), "POST", b, null).statusCode()).isEqualTo(204);
        assertThat(unreadInteractions(recipient)).isEqualTo(2);
        assertThat(pendingDevices(refreshed)).isEmpty();
        assertThat(pendingDevices(invitation)).containsExactly(device);
        assertThat(pendingDevices(congrats)).containsExactly(device);
        var history = json.readTree(recipient.get(friend + "/chat").body()).path("items");
        assertThat(history).hasSize(2);
        assertThat(history.get(0).path("invitationStatus").asString()).isEqualTo("PENDING");
        assertThat(history.get(1).path("body").asString()).isEqualTo("✨ 응원해요");
        assertThat(recipient.write(friend + "?accepted=true", "DELETE", b, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(recipient.get("/api/interactions").body()).path("items")).isEmpty();
        assertThat(jdbc.queryForList("SELECT 1 FROM interaction_push WHERE subscription_id=?", device)).isEmpty();
        assertError(sender.postWithKey(cheers, key, a, cheer), 404, "NOT_FOUND");
        assertError(recipient.write(interactionReadPath(congrats), "POST", b, null), 404, "NOT_FOUND");
    }

    private static JsonNode friendActivity(JsonNode items, String phrase) {
        for (var item : items) {
            if ("FRIEND".equals(item.path("kind").asString())
                    && (phrase == null ? !item.hasNonNull("cheer") : phrase.equals(item.path("cheer").asString("")))) {
                return item;
            }
        }
        throw new AssertionError("Missing friend interaction for " + phrase);
    }

    private static String interactionReadPath(JsonNode item) {
        return "/api/interactions/" + item.path("id").asString() + "/read/" + item.path("eventId").asString();
    }

    private List<UUID> pendingDevices(JsonNode item) {
        return jdbc.queryForList("SELECT subscription_id FROM interaction_push WHERE event_id=? AND pending",
                UUID.class, UUID.fromString(item.path("eventId").asString()));
    }

    private int unreadInteractions(Browser actor) throws Exception {
        var response = actor.get("/api/inbox/unread-count");
        assertPrivateNoStore(response);
        var totals = json.readTree(response.body());
        assertThat(totals.path("viewer").asString()).isEqualTo(accountId(actor).toString());
        assertThat(totals.path("notices").asInt()).isZero();
        return totals.path("interactions").asInt();
    }

    @Test
    void friendInvitesExpireAreSingleUseAndKeepNotesPrivate() throws Exception {
        var a = signIn("invite-sender", "한결");
        var b = signIn("invite-guest", "가을");
        var c = signIn("invite-other", "은서");
        String ca = csrfToken(a), cb = csrfToken(b), cc = csrfToken(c);
        String friends = "/api/friends", invites = friends + "/invitations";
        var response = a.write(invites, "POST", ca, null);
        assertPrivateNoStore(response);
        String old = json.writeValueAsString(Map.of("token", json.readTree(response.body()).get("token").asString()));
        jdbc.update("UPDATE friend_invitations SET expires_at = '2000-01-01' WHERE owner_id=?", UUID.fromString(accountId(a).toString()));
        assertError(b.write(friends, "POST", cb, old), 404, "NOT_FOUND");
        var fresh = json.readTree(a.write(invites, "POST", ca, null).body());
        String token = json.writeValueAsString(Map.of("token", fresh.get("token").asString()));
        assertThat(b.write(invites + "/preview", "POST", cb, token).body()).contains("한결").doesNotContain("token");
        assertError(a.write(friends, "POST", ca, token), 400, "VALIDATION_FAILED");
        assertThat(b.write(friends, "POST", cb, token).statusCode()).isEqualTo(204);
        assertError(c.write(friends, "POST", cc, token), 404, "NOT_FOUND");
        String path = friends + "/" + json.readTree(a.get(friends).body()).path("items").get(0).get("id").asString();
        String note = "{\"note\":\"독서 모임\"}";
        assertError(b.write(path, "PATCH", cb, note), 404, "NOT_FOUND");
        assertThat(a.write(path + "/accept", "POST", ca, null).statusCode()).isEqualTo(204);
        assertError(c.write(path, "PATCH", cc, note), 404, "NOT_FOUND");
        assertThat(b.write(path, "PATCH", cb, note).statusCode()).isEqualTo(204);
        assertThat(b.get(friends).body()).contains("독서 모임").doesNotContain("codeSuffix");
        assertThat(a.get(friends).body()).doesNotContain("독서 모임");
        assertThat(b.write(path, "PATCH", cb, "{\"note\":null}").statusCode()).isEqualTo(204);
        assertThat(b.get(friends).body()).doesNotContain("독서 모임");
    }

    @Test
    void sendsPrivateTeamInvitationsOnlyToCurrentFriendsAndChecksEveryAcceptance() throws Exception {
        var leader = signIn("team-invite-leader", "친구 팀장");
        var friend = signIn("team-invite-friend", "초대 친구");
        var other = signIn("team-invite-other", "외부인");
        String l = csrfToken(leader), f = csrfToken(friend), o = csrfToken(other);
        String team = createTeamPath(leader, l), send = team + "/friend-invitations", list = team + "/invitees";
        String friends = "/api/friends";
        assertThat(friend.write(friends, "POST", f, json.writeValueAsString(Map.of("accountId", accountId(leader))))
                .statusCode()).isEqualTo(204);
        String id = json.readTree(leader.get(friends).body()).get("items").get(0).get("id").asString();
        String room = friends + "/" + id;
        String body = "{\"friendshipId\":\"" + id + "\",\"replacing\":null}";
        String key = UUID.randomUUID().toString();
        assertThat(json.readTree(leader.get(list).body()).get("items")).isEmpty();
        assertError(leader.postWithKey(send, key, l, body), 404, "NOT_FOUND");
        assertThat(leader.write(room + "/accept", "POST", l, null).statusCode()).isEqualTo(204);
        assertThat(leader.write(room, "PATCH", l, "{\"note\":\"나만 보는 메모\"}").statusCode()).isEqualTo(204);
        var candidates = leader.get(list);
        assertPrivateNoStore(candidates);
        assertThat(candidates.body()).contains("초대 친구", "나만 보는 메모", "\"member\":false");
        assertError(other.get(list), 404, "NOT_FOUND");
        assertError(other.postWithKey(send, key, o, body), 404, "NOT_FOUND");
        assertError(leader.postWithKey(send, key, null, body), 403, "CSRF_INVALID");
        var old = issue(leader, team + "/invitations", l);
        assertError(leader.postWithKey(send, key, l, body), 409, "VERSION_CONFLICT");
        assertError(friend.write("/api/invitations/" + old.id() + "/accept", "POST", f, null), 404, "NOT_FOUND");
        String replacing = body.replace("null", "\"" + old.id() + "\"");
        for (int n = 0; n < 2; n++) {
            assertThat(leader.postWithKey(send, key, l, replacing).statusCode()).isEqualTo(204);
        }
        assertError(friend.acceptInvitation(old.token(), f), 410, "INVITE_UNAVAILABLE");
        var detail = json.readTree(leader.get(team).body());
        assertThat(detail.get("invitedFriendshipId").asString()).isEqualTo(id);
        String invitation = detail.get("activeInvitationId").asString();
        String accept = "/api/invitations/" + invitation + "/accept";
        assertError(leader.write(team + "/invitations", "POST", l, null), 409, "VERSION_CONFLICT");
        assertError(leader.write(team + "/invitations", "POST", l, "{\"replacing\":null}"), 409, "VERSION_CONFLICT");
        assertError(leader.write(team + "/invitations", "POST", l, "{\"replacing\":\"" + old.id() + "\"}"),
                409, "VERSION_CONFLICT");
        assertError(other.acceptInvitation("friend:" + invitation, o), 400, "VALIDATION_FAILED");
        assertError(other.acceptInvitation(invitation, o), 404, "NOT_FOUND");
        var history = friend.get(room + "/chat");
        assertThat(json.readTree(history.body()).get("items")).hasSize(1);
        assertThat(history.body()).contains(invitation, "PENDING", "초대 검증 팀")
                .doesNotContain("/invite", "token", "나만 보는 메모");
        assertThat(leader.write(team, "PATCH", l, "{\"name\":\"모임 이름 변경\"}").statusCode()).isEqualTo(200);
        assertThat(friend.get(room + "/chat").body()).contains("모임 이름 변경").doesNotContain("초대 검증 팀");
        assertError(leader.write(accept, "POST", l, null), 404, "NOT_FOUND");
        assertError(other.write(accept, "POST", o, null), 404, "NOT_FOUND");
        assertError(friend.get(team), 404, "NOT_FOUND");
        assertError(friend.write(accept, "POST", null, null), 403, "CSRF_INVALID");
        for (int n = 0; n < 2; n++) {
            assertThat(friend.write(accept, "POST", f, null).statusCode()).isEqualTo(200);
        }
        assertThat(json.readTree(friend.get(team).body()).get("members")).hasSize(2);
        assertThat(leader.get(list).body()).contains("\"member\":true");
        assertThat(leader.get(room + "/chat").body()).contains("ACCEPTED");
        assertError(friend.get(list), 403, "FORBIDDEN");
        assertError(friend.postWithKey(send, key, f, body), 403, "FORBIDDEN");
        assertError(leader.postWithKey(send, UUID.randomUUID().toString(), l, body), 409, "VERSION_CONFLICT");
        assertThat(leader.write(team + "/members/" + membershipId(leader, team, 1), "DELETE", l, null)
                .statusCode()).isEqualTo(204);
        assertError(friend.write(accept, "POST", f, null), 409, "INVITE_USED");

        for (String reason : List.of("expired", "replaced", "ended")) {
            assertThat(leader.postWithKey(send, UUID.randomUUID().toString(), l, body).statusCode()).isEqualTo(204);
            String latest = json.readTree(leader.get(team).body()).get("activeInvitationId").asString();
            if (reason.equals("expired")) {
                jdbc.update("UPDATE invitations SET expires_at = '2000-01-01' WHERE id=?", UUID.fromString(latest));
                assertThat(friend.get(room + "/chat").body()).contains("EXPIRED");
            } else if (reason.equals("replaced")) {
                var link = leader.write(team + "/invitations", "POST", l, "{\"replacing\":\"" + latest + "\"}");
                assertThat(link.statusCode()).isEqualTo(201);
                assertThat(friend.get(room + "/chat").body()).contains("REVOKED");
                assertThat(leader.write(team + "/invitations/" + json.readTree(link.body()).get("id").asString(), "DELETE", l, null)
                        .statusCode()).isEqualTo(204);
            } else {
                assertThat(friend.write(room + "?accepted=true", "DELETE", f, null).statusCode()).isEqualTo(204);
                assertThat(json.readTree(leader.get(team).body()).get("activeInvitationId").isNull()).isTrue();
            }
            var refused = friend.write("/api/invitations/" + latest + "/accept", "POST", f, null);
            if (reason.equals("ended")) assertError(refused, 404, "NOT_FOUND");
            else assertError(refused, 410, "INVITE_UNAVAILABLE");
            assertError(friend.get(team), 404, "NOT_FOUND");
        }
    }

    @Test
    void doesNotMistakeAnErasedFriendsPrivateInvitationForAnActiveLink() throws Exception {
        var leader = signIn("team-invite-erasure-leader", "초대한 팀장");
        var friend = signIn("team-invite-erasure-member", "삭제할 계정");
        String l = csrfToken(leader), f = csrfToken(friend), team = createTeamPath(leader, l);
        UUID account = accountId(friend);
        assertThat(leader.write("/api/friends", "POST", l, json.writeValueAsString(Map.of("accountId", account)))
                .statusCode()).isEqualTo(204);
        String id = json.readTree(friend.get("/api/friends").body()).get("items").get(0).get("id").asString();
        assertThat(friend.write("/api/friends/" + id + "/accept", "POST", f, null).statusCode()).isEqualTo(204);
        assertThat(leader.postWithKey(team + "/friend-invitations", UUID.randomUUID().toString(), l,
                "{\"friendshipId\":\"" + id + "\",\"replacing\":null}").statusCode()).isEqualTo(204);
        String invite = json.readTree(leader.get(team).body()).get("activeInvitationId").asString();
        assertThat(invite).isNotBlank();
        jdbc.update("UPDATE accounts SET deleted_at = CURRENT_TIMESTAMP WHERE id = ?", account);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM friend_chat_messages WHERE id = ?",
                Integer.class, UUID.fromString(invite))).isZero();
        assertThat(json.readTree(leader.get(team).body()).get("activeInvitationId").isNull()).isTrue();
        assertThat(leader.write(team + "/invitations", "POST", l, "{\"replacing\":null}").statusCode()).isEqualTo(201);
    }

    private ChatReader badgeReader(Browser actor, String room) throws Exception {
        UUID viewer = accountId(actor);
        var reader = new ChatReader(actor, room, "http://localhost:5174");
        var ready = json.readTree(reader.next());
        assertThat(ready.path("type").asString()).isEqualTo("ready");
        assertThat(ready.path("viewer").asString()).isEqualTo(viewer.toString());
        assertThat(ready.path("badge").isBoolean() && ready.path("badge").asBoolean()).isTrue();
        return reader;
    }

    private void assertChatBadge(ChatReader reader, Browser actor, int seq, int notices, int interactions) throws Exception {
        var response = actor.get("/api/inbox/unread-count");
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        var totals = json.readTree(response.body());
        assertThat(totals.path("viewer").asString()).isEqualTo(accountId(actor).toString());
        assertThat(totals.path("notices").asInt()).isEqualTo(notices);
        assertThat(totals.path("interactions").asInt()).isEqualTo(interactions);
        var reply = json.readTree(reader.request("badge:" + seq));
        assertThat(reply).isEqualTo(json.createObjectNode().put("type", "badge").put("seq", seq)
                .put("count", notices + interactions));
    }

    @Test
    void chatBadgeReturnsFreshHttpTotalOnlyToRequestingTabAndDoesNotMarkRead() throws Exception {
        var leader = signIn("badge-lead", "하늘");
        var member = signIn("badge-member", "바다");
        String a = csrfToken(leader), b = csrfToken(member);
        String team = createTeamPath(leader, a), chat = team + "/chat";
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b)
                .statusCode()).isEqualTo(200);
        try (var reader = badgeReader(member, chat); var tab = badgeReader(member, chat);
                var peer = badgeReader(leader, chat)) {
            assertChatBadge(reader, member, 1, 0, 0);
            var notice = json.createObjectNode().put("title", "알림").put("body", "개인에게 보낸 공지")
                    .put("audience", "SELECTED").putNull("deliverAt").putNull("sourceMessageId");
            notice.putArray("membershipIds").add(ownMembershipId(member, team));
            assertThat(leader.postWithKey(team + "/notices", UUID.randomUUID().toString(), a, notice.toString())
                    .statusCode()).isEqualTo(202);
            var sent = leader.postWithKey(chat, UUID.randomUUID().toString(), a, "{\"body\":\"새 메시지\"}");
            assertThat(sent.statusCode()).isEqualTo(204);
            String event = sent.headers().firstValue("X-Chat-Message").orElseThrow();
            for (var connection : List.of(reader, tab, peer)) {
                // No badge from another tab or another user may precede the broadcast.
                var message = json.readTree(connection.next()).path("message");
                assertThat(message.path("id").asString()).isEqualTo(event);
                assertThat(message.path("mine").asBoolean()).isEqualTo(connection == peer);
            }

            Thread.sleep(350);
            assertChatBadge(reader, member, 2, 1, 1);
            String read = "/api/interactions/read-chat/" + event;
            assertError(member.write(read, "POST", null, null), 403, "CSRF_INVALID");
            assertChatBadge(tab, member, 1, 1, 1);
            assertChatBadge(peer, leader, 1, 0, 0);
            assertThat(member.write(read, "POST", b, null).statusCode()).isEqualTo(204);
            Thread.sleep(350);
            assertChatBadge(reader, member, 3, 1, 0);
            var inbox = json.readTree(member.get("/api/notices").body()).path("items");
            assertThat(inbox).hasSize(1);
            String noticeId = inbox.get(0).path("id").asString();
            assertThat(member.write("/api/notices/" + noticeId + "/read", "PUT", b, null).statusCode()).isEqualTo(200);
            Thread.sleep(350);
            assertChatBadge(reader, member, 4, 0, 0);
        }
    }

    @Test
    void chatBadgeCoexistsWithConcurrentFriendDeliveryThenRejectsUnfriendedViewer() throws Exception {
        var sender = signIn("badge-friend-from", "하늘");
        var recipient = signIn("badge-friend-to", "바다");
        String a = csrfToken(sender), b = csrfToken(recipient);
        String request = json.writeValueAsString(Map.of("accountId", accountId(recipient)));
        assertThat(sender.write("/api/friends", "POST", a, request).statusCode()).isEqualTo(204);
        String friend = "/api/friends/" + json.readTree(recipient.get("/api/friends").body())
                .path("items").get(0).path("id").asString();
        assertThat(recipient.write(friend + "/accept", "POST", b, null).statusCode()).isEqualTo(204);
        String room = friend + "/chat";
        try (var reader = badgeReader(sender, room); var peer = badgeReader(recipient, room)) {
            // Our own message cannot change our unread FRIEND_ACCEPTED count, whichever frame arrives first.
            var post = sender.postWithKeyAsync(room, UUID.randomUUID().toString(), a, "{\"body\":\"함께 확인\"}");
            reader.socket.sendText("badge:1", true).get(5, TimeUnit.SECONDS);
            var response = post.get(5, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(204);
            String id = response.headers().firstValue("X-Chat-Message").orElseThrow();
            var first = json.readTree(reader.next());
            var second = json.readTree(reader.next());
            boolean badgeFirst = first.path("type").asString().equals("badge");
            assertThat(badgeFirst ? first : second)
                    .isEqualTo(json.createObjectNode().put("type", "badge").put("seq", 1).put("count", 1));
            assertThat((badgeFirst ? second : first).path("message").path("id").asString()).isEqualTo(id);
            assertThat(json.readTree(peer.next()).path("message").path("id").asString()).isEqualTo(id);
            assertChatBadge(peer, recipient, 1, 0, 1);
            Thread.sleep(350);
            assertChatBadge(reader, sender, 2, 0, 1);
            assertThat(recipient.write(friend + "?accepted=true", "DELETE", b, null).statusCode()).isEqualTo(204);
            Thread.sleep(350);
            assertThat(reader.request("badge:3")).isEqualTo("close:1008");
            assertThat(peer.request("badge:2")).isEqualTo("close:1008");
        }
    }

    @Test
    void chatBadgeRejectsRemovedMembersAndDoesNotReviveOldSocketsAfterRejoin() throws Exception {
        var leader = signIn("badge-roster-lead", "팀장");
        var member = signIn("badge-roster-member", "참가자");
        String a = csrfToken(leader), b = csrfToken(member);
        String team = createTeamPath(leader, a), chat = team + "/chat";
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b)
                .statusCode()).isEqualTo(200);
        String path = team + "/members/" + ownMembershipId(member, team);
        try (var revoked = badgeReader(member, chat); var old = badgeReader(member, chat)) {
            assertThat(leader.write(path, "DELETE", a, null).statusCode()).isEqualTo(204);
            assertThat(revoked.request("badge:1")).isEqualTo("close:1008");
            assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b)
                    .statusCode()).isEqualTo(200);
            assertThat(old.request("badge:1")).isEqualTo("close:1008");
        }
        try (var fresh = badgeReader(member, chat)) {
            assertChatBadge(fresh, member, 1, 0, 0);
        }
    }

    @Test
    void chatBadgeRechecksExpiryLogoutPrincipalAndDeletionAtRequestTime() throws Exception {
        var actor = signIn("badge-session", "겨울");
        UUID id = accountId(actor);
        String room = createTeamPath(actor, csrfToken(actor)) + "/chat";
        var sid = jdbc.queryForObject("SELECT primary_id FROM spring_session WHERE principal_name=?",
                String.class, id.toString());
        for (String change : List.of("expiry_time=0", "push_logout_started=true", "principal_name=gen_random_uuid()::text")) {
            try (var reader = badgeReader(actor, room)) {
                Long expiry = jdbc.queryForObject("SELECT expiry_time FROM spring_session WHERE primary_id=?", Long.class, sid);
                try {
                    assertThat(jdbc.update("UPDATE spring_session SET " + change + " WHERE primary_id=?", sid)).isOne();
                    assertThat(reader.request("badge:1")).as(change).isEqualTo("close:1008");
                } finally {
                    jdbc.update("""
                            UPDATE spring_session SET expiry_time=?, push_logout_started=false, principal_name=?
                            WHERE primary_id=?
                            """, expiry, id.toString(), sid);
                }
            }
        }
        UUID deletion = UUID.randomUUID();
        try (var reader = badgeReader(actor, room)) {
            assertChatBadge(reader, actor, 1, 0, 0);
            assertThat(jdbc.update("""
                    INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                    SELECT id, account_identity_hash(oidc_issuer, oidc_subject), ?, now() FROM accounts WHERE id=?
                    """, deletion, id)).isOne();
            Thread.sleep(350);
            assertThat(reader.request("badge:2")).isEqualTo("close:1008");
        } finally {
            jdbc.update("DELETE FROM account_deletion_ledger WHERE account_id=? AND request_id=?", id, deletion);
        }
    }

    @Test
    void chatBadgeRequiresPacedSequentialTextRequestsAndRejectsBinary() throws Exception {
        var actor = signIn("badge-format", "봄");
        String room = createTeamPath(actor, csrfToken(actor)) + "/chat";
        for (String invalid : List.of("badge", "badge:0", "badge:01", "badge:-1", "badge:2", "badge:1\n",
                "badge:1:other", "badge:" + "9".repeat(64))) {
            try (var reader = badgeReader(actor, room)) {
                reader.requirePolicyClose(invalid);
            }
        }
        try (var reader = badgeReader(actor, room)) {
            reader.requireBinaryPolicyClose();
        }
        try (var fast = badgeReader(actor, room); var duplicate = badgeReader(actor, room)) {
            assertChatBadge(fast, actor, 1, 0, 0);
            assertThat(fast.request("badge:2")).isEqualTo("close:1008");
            assertChatBadge(duplicate, actor, 1, 0, 0);
            Thread.sleep(350); // A replay must fail even after the rate limit has elapsed.
            assertThat(duplicate.request("badge:1")).isEqualTo("close:1008");
        }
    }

    @Test
    void chatSocketDeliversOnlyCommittedAuthorizedMessages() throws Exception {
        var a = signIn("live-a", "하늘");
        var b = signIn("live-b", "한결");
        String ca = csrfToken(a), cb = csrfToken(b);
        String origin = "http://localhost:5174";
        String team = createTeamPath(a, ca), room = team + "/chat";
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ChatReader(a, room, "https://wrong.invalid"))
                .hasCauseInstanceOf(java.net.http.WebSocketHandshakeException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> new ChatReader(b, room, origin))
                .hasCauseInstanceOf(java.net.http.WebSocketHandshakeException.class);
        assertThat(b.acceptInvitation(issue(a, team + "/invitations", ca).token(), cb).statusCode()).isEqualTo(200);
        String key = UUID.randomUUID().toString(), text = "{\"body\":\"실시간 대화\"}";
        UUID other = accountId(b);
        try (var sender = new ChatReader(a, room, origin); var reader = new ChatReader(b, room, origin)) {
            assertThat(sender.next()).contains("\"ready\"", accountId(a).toString());
            assertThat(reader.next()).contains("\"ready\"", other.toString());
            var sent = a.postWithKey(room, key, ca, text);
            assertThat(sent.statusCode()).isEqualTo(204);
            String id = sent.headers().firstValue("X-Chat-Message").orElseThrow();
            assertThat(sender.next()).contains(id, "\"mine\":true", "\"previous\":0");
            assertThat(json.readTree(reader.next()).path("message"))
                    .isEqualTo(json.readTree(b.get(room).body()).path("items").get(0));
            assertThat(a.postWithKey(room, key, ca, text).headers().firstValue("X-Chat-Message")).isEmpty();
            long sequence = json.readTree(b.get(room).body()).path("items").get(0).path("sequence").asLong();
            assertThat(a.postWithKey(room, UUID.randomUUID().toString(), ca, text).statusCode()).isEqualTo(204);
            assertThat(json.readTree(reader.next()).path("previous").asLong()).isEqualTo(sequence);
            jdbc.update("UPDATE memberships SET revoked_at = now() WHERE account_id = ?", other);
            assertThat(a.postWithKey(room, UUID.randomUUID().toString(), ca, text).statusCode()).isEqualTo(204);
            assertThat(reader.next()).isEqualTo("close:1008");
        }
        var request = json.writeValueAsString(Map.of("accountId", other));
        assertThat(a.write("/api/friends", "POST", ca, request).statusCode()).isEqualTo(204);
        String friend = "/api/friends/" + json.readTree(b.get("/api/friends").body()).path("items").get(0).path("id").asString();
        assertThat(b.write(friend + "/accept", "POST", cb, null).statusCode()).isEqualTo(204);
        try (var reader = new ChatReader(b, friend + "/chat", origin)) {
            assertThat(reader.next()).contains("\"ready\"");
            assertThat(a.postWithKey(friend + "/chat", key, ca, text).statusCode()).isEqualTo(204);
            assertThat(reader.next()).contains("\"mine\":false", "실시간 대화");
            jdbc.update("DELETE FROM spring_session WHERE principal_name = ?", other.toString());
            assertThat(a.postWithKey(friend + "/chat", UUID.randomUUID().toString(), ca, text).statusCode()).isEqualTo(204);
            assertThat(reader.next()).isEqualTo("close:1008");
        }
        for (String revoke : List.of(
                "UPDATE spring_session SET push_logout_started = true WHERE principal_name = ?",
                "DELETE FROM spring_session_attributes WHERE attribute_name = 'SPRING_SECURITY_CONTEXT'"
                        + " AND session_primary_id IN (SELECT primary_id FROM spring_session WHERE principal_name = ?)")) {
            var otherBrowser = signIn("live-b", "한결");
            try (var reader = new ChatReader(otherBrowser, friend + "/chat", origin)) {
                assertThat(reader.next()).contains("\"ready\"");
                assertThat(jdbc.update(revoke, other.toString())).isPositive();
                assertThat(a.postWithKey(friend + "/chat", UUID.randomUUID().toString(), ca, text).statusCode()).isEqualTo(204);
                assertThat(reader.next()).isEqualTo("close:1008");
            }
        }
    }

    @Test
    void directPairRechecksBothSessionsAndClaimsConcurrentRetriesOnlyOnce() throws Exception {
        var a = signIn("pair-claim-a", "친구 하나");
        var b = signIn("pair-claim-b", "친구 둘");
        String csrf = csrfToken(a), otherCsrf = csrfToken(b);
        UUID recipient = accountId(b);
        var request = json.writeValueAsString(Map.of("accountId", recipient));
        assertThat(a.write("/api/friends", "POST", csrf, request).statusCode()).isEqualTo(204);
        String friend = "/api/friends/" + json.readTree(b.get("/api/friends").body()).path("items").get(0).path("id").asString();
        String room = friend + "/chat", origin = "http://localhost:5174";
        String key = UUID.randomUUID().toString(), text = "{\"body\":\"동시 재전송\"}";
        assertError(a.postWithKey(room, key, csrf, "{\"body\":\" \"}"), 404, "NOT_FOUND");
        assertThat(b.write(friend + "/accept", "POST", otherCsrf, null).statusCode()).isEqualTo(204);
        assertError(a.postWithKey(room, key, csrf, "{\"body\":\" \"}"), 400, "VALIDATION_FAILED");
        try (var sender = new ChatReader(a, room, origin); var reader = new ChatReader(b, room, origin)) {
            assertThat(sender.next()).contains("\"ready\"");
            assertThat(reader.next()).contains("\"ready\"");
            var first = a.postWithKeyAsync(room, key, csrf, text);
            var second = a.postWithKeyAsync(room, key, csrf, text);
            var responses = List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS));
            assertThat(responses).allMatch(r -> r.statusCode() == 204);
            var ids = responses.stream().flatMap(r -> r.headers().firstValue("X-Chat-Message").stream()).toList();
            assertThat(ids).hasSize(1);
            assertThat(sender.next()).contains(ids.getFirst(), "\"mine\":true", "\"previous\":0");
            var event = json.readTree(reader.next()).path("message");
            assertThat(event.path("id").asString()).isEqualTo(ids.getFirst());
            assertThat(event).isEqualTo(json.readTree(b.get(room).body()).path("items").get(0));
            assertError(a.postWithKey(room, key, csrf, "{\"body\":\"다른 내용\"}"), 409, "IDEMPOTENCY_KEY_REUSED");
            assertThat(jdbc.update("UPDATE spring_session SET push_logout_started = true WHERE principal_name = ?",
                    recipient.toString())).isPositive();
            var next = a.postWithKey(room, UUID.randomUUID().toString(), csrf, text);
            assertThat(next.statusCode()).isEqualTo(204);
            var sent = json.readTree(sender.next());
            assertThat(sent.path("previous").asLong()).isEqualTo(event.path("sequence").asLong());
            assertThat(sent.path("message").path("id").asString())
                    .isEqualTo(next.headers().firstValue("X-Chat-Message").orElseThrow());
            assertThat(reader.next()).isEqualTo("close:1008");
        }
    }

    private final class ChatReader extends SocketReader {
        ChatReader(Browser browser, String path, String origin) throws Exception {
            super(browser, path + "/live", origin);
        }

        @Override String next() throws Exception {
            String frame;
            do { frame = super.next(); } while (".".equals(frame)); // Ignore only the chat heartbeat.
            return frame;
        }
    }

    private class SocketReader implements java.net.http.WebSocket.Listener, AutoCloseable {
        final java.net.http.WebSocket socket;
        final java.util.concurrent.BlockingQueue<String> frames = new java.util.concurrent.LinkedBlockingQueue<>();
        final CompletableFuture<Void> pong = new CompletableFuture<>();
        final StringBuilder frame = new StringBuilder();

        SocketReader(Browser browser, String path, String origin) throws Exception {
            URI url = URI.create(app(path).toString().replace("http:", "ws:"));
            socket = browser.client.newWebSocketBuilder().header("Origin", origin).buildAsync(url, this)
                    .get(10, TimeUnit.SECONDS);
        }

        @Override public CompletableFuture<?> onText(java.net.http.WebSocket ws, CharSequence data, boolean last) {
            frame.append(data);
            if (last) {
                frames.add(frame.toString());
                frame.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override public CompletableFuture<?> onPong(java.net.http.WebSocket ws, java.nio.ByteBuffer data) {
            ws.request(1);
            pong.complete(null);
            return null;
        }

        @Override public void onError(java.net.http.WebSocket ws, Throwable error) {
            pong.completeExceptionally(error);
            frames.add("transport:" + error.getClass().getSimpleName());
        }

        @Override public CompletableFuture<?> onClose(java.net.http.WebSocket ws, int status, String reason) {
            frames.add("close:" + status);
            return null;
        }

        void requirePolicyClose(String invalid) throws Exception {
            awaitRoundTrip();
            assertPolicyClose(request(invalid));
        }

        void requireBinaryPolicyClose() throws Exception {
            awaitRoundTrip();
            socket.sendBinary(java.nio.ByteBuffer.wrap(new byte[]{1}), true).get(5, TimeUnit.SECONDS);
            assertPolicyClose(next());
        }

        private void awaitRoundTrip() throws Exception {
            // The server sends its greeting asynchronously. Confirm a round trip before provoking a close.
            socket.sendPing(java.nio.ByteBuffer.allocate(0)).get(5, TimeUnit.SECONDS);
            pong.get(5, TimeUnit.SECONDS);
        }

        private void assertPolicyClose(String outcome) {
            assertThat(outcome).as("close frame timeout").isNotNull();
            assertThat(outcome).as("transport failure").doesNotStartWith("transport:");
            assertThat(outcome).as("unexpected data").startsWith("close:");
            assertThat(outcome).as("policy rejection").isEqualTo("close:1008");
        }

        String request(String text) throws Exception {
            socket.sendText(text, true).get(5, TimeUnit.SECONDS);
            return next();
        }

        String next() throws Exception { return frames.poll(5, TimeUnit.SECONDS); }
        @Override public void close() {
            // Let the JDK reply to an inbound Close. Aborting from the polling thread can
            // otherwise interrupt its closing handshake before the listener has returned.
            if (!socket.isInputClosed()) socket.abort();
        }
    }

    @Test
    void isolatesFriendTeamAndMeetingChatIncludingRevocationAndRetries() throws Exception {
        var a = signIn("spaces-a", "하늘");
        var b = signIn("spaces-b", "한결");
        var c = signIn("spaces-c", "한결");
        String ca = csrfToken(a), cb = csrfToken(b), cc = csrfToken(c);
        String friends = "/api/friends";
        var request = json.writeValueAsString(Map.of("accountId", accountId(b)));
        assertError(new Browser().get(friends), 401, "AUTH_REQUIRED");
        assertError(a.write(friends, "POST", null, request), 403, "CSRF_INVALID");
        assertError(b.write(friends, "POST", cb, request), 400, "VALIDATION_FAILED");
        assertThat(a.write(friends, "POST", ca, request).statusCode()).isEqualTo(204);
        assertError(a.write(friends, "POST", ca, request), 409, "VERSION_CONFLICT");
        var incoming = json.readTree(b.get(friends).body()).path("items").get(0);
        assertThat(incoming.path("status").asString()).isEqualTo("RECEIVED");
        String connection = friends + "/" + incoming.path("id").asString();
        String direct = connection + "/chat";
        String key = UUID.randomUUID().toString();
        String secret = "{\"body\":\"친구만 보는 내용\"}";
        assertError(a.get(direct), 404, "NOT_FOUND");
        assertError(b.postWithKey(direct, key, cb, secret), 404, "NOT_FOUND");
        assertError(a.write(connection + "/accept", "POST", ca, null), 404, "NOT_FOUND");
        assertError(c.write(connection + "/accept", "POST", cc, null), 404, "NOT_FOUND");
        assertThat(b.write(connection + "/accept", "POST", cb, null).statusCode()).isEqualTo(204);
        assertError(a.write(connection + "?accepted=false", "DELETE", ca, null), 404, "NOT_FOUND");
        assertError(c.get(direct), 404, "NOT_FOUND");
        assertError(c.postWithKey(direct, key, cc, secret), 404, "NOT_FOUND");
        assertError(c.write(connection + "?accepted=true", "DELETE", cc, null), 404, "NOT_FOUND");
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(a.postWithKey(direct, key, ca, secret).statusCode()).isEqualTo(204);
        }
        assertError(a.postWithKey(direct, key, ca, "{\"body\":\"다른 내용\"}"), 409, "IDEMPOTENCY_KEY_REUSED");
        var reply = b.get(direct);
        assertPrivateNoStore(reply);
        assertThat(json.readTree(reply.body()).path("items").size()).isOne();
        assertThat(reply.body()).contains("친구만 보는 내용", "\"mine\":false");
        long head = json.readTree(reply.body()).path("items").get(0).path("sequence").asLong();
        var unchanged = b.get(direct + "?after=" + head);
        assertPrivateNoStore(unchanged);
        assertThat(json.readTree(unchanged.body()).path("viewer").asString()).isEqualTo(accountId(b).toString());
        assertThat(json.readTree(unchanged.body()).path("items").size()).isZero();
        assertError(c.get(direct + "?after=" + head), 404, "NOT_FOUND");
        for (String invalid : List.of("", "0", "-1", "abc", "9223372036854775808")) {
            assertError(b.get(direct + "?after=" + invalid), 400, "VALIDATION_FAILED");
        }
        String team = createTeamPath(a, ca);
        String another = createTeamPath(a, ca);
        assertThat(b.acceptInvitation(issue(a, team + "/invitations", ca).token(), cb).statusCode()).isEqualTo(200);
        String meeting = createMeetingPath(a, ca, team, UNSCHEDULED_MEETING);
        String teamRoom = team + "/chat", call = meeting + "/chat";
        var emptyRoom = b.get(teamRoom);
        assertThat(emptyRoom.statusCode()).isEqualTo(200);
        var emptyItems = json.readTree(emptyRoom.body()).path("items");
        assertThat(emptyItems.isArray()).isTrue();
        assertThat(emptyItems.size()).isZero();
        assertError(c.get(teamRoom), 404, "NOT_FOUND");
        assertError(b.get(another + "/chat"), 404, "NOT_FOUND");
        assertThat(a.postWithKey(teamRoom, key, ca, "{\"body\":\"평소 팀 대화\"}").statusCode()).isEqualTo(204);
        assertThat(a.postWithKey(call, key, ca, "{\"body\":\"통화 중 대화\"}").statusCode()).isEqualTo(201);
        assertThat(b.get(teamRoom).body()).contains("평소 팀 대화").doesNotContain("친구만 보는 내용", "통화 중 대화");
        assertThat(b.get(call).body()).contains("통화 중 대화").doesNotContain("평소 팀 대화", "친구만 보는 내용");
        for (String chat : List.of(teamRoom, call)) {
            String event = json.readTree(b.get(chat).body()).path("items").get(0).path("id").asString();
            assertThat(b.write("/api/interactions/read-chat/" + event, "POST", cb, null).statusCode()).isEqualTo(204);
            assertThat(jdbc.queryForObject("SELECT read_at IS NOT NULL FROM current_interactions WHERE account_id=? AND event_id=?",
                    Boolean.class, accountId(b), UUID.fromString(event))).isTrue();
        }
        assertThat(a.get(direct).body()).contains("친구만 보는 내용").doesNotContain("평소 팀 대화", "통화 중 대화");
        assertThat(json.readTree(a.get(another + "/chat").body()).path("items").size()).isZero();
        assertError(b.get(another + "/chat"), 404, "NOT_FOUND");
        assertError(b.postWithKey(another + "/chat", key, cb, secret), 404, "NOT_FOUND");
        assertError(b.postWithKey(teamRoom, key, cb, "{\"body\":\"   \"}"), 400, "VALIDATION_FAILED");
        assertError(b.get(teamRoom + "?cursor=-1"), 400, "VALIDATION_FAILED");
        long teamHead = json.readTree(b.get(teamRoom).body()).path("items").get(0).path("sequence").asLong();
        assertThat(json.readTree(b.get(teamRoom + "?after=" + teamHead).body()).path("items").size()).isZero();
        assertThat(a.postWithKey(teamRoom, UUID.randomUUID().toString(), ca,
                "{\"body\":\"새 팀 대화\"}").statusCode()).isEqualTo(204);
        assertThat(b.get(teamRoom + "?after=" + teamHead).body())
                .contains("새 팀 대화").doesNotContain("평소 팀 대화", "친구만 보는 내용");
        assertThat(b.write(connection + "?accepted=true", "DELETE", cb, null).statusCode()).isEqualTo(204);
        assertError(a.get(direct + "?after=" + head), 404, "NOT_FOUND");
        assertError(a.get(direct), 404, "NOT_FOUND");
        assertError(a.postWithKey(direct, key, ca, secret), 404, "NOT_FOUND");
        assertThat(a.write(friends, "POST", ca, request).statusCode()).isEqualTo(204);
        var next = friends + "/" + json.readTree(b.get(friends).body()).path("items").get(0).path("id").asString();
        assertThat(next).isNotEqualTo(connection);
        assertThat(b.write(next + "/accept", "POST", cb, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(a.get(next + "/chat").body()).path("items").size()).isZero();
        for (int i = 1; i <= 31; i++) {
            assertThat(a.postWithKey(next + "/chat", UUID.randomUUID().toString(), ca,
                    "{\"body\":\"새 대화 " + i + "\"}").statusCode()).isEqualTo(204);
        }
        var recent = json.readTree(b.get(next + "/chat").body());
        assertThat(recent.path("items").size()).isEqualTo(30);
        var older = json.readTree(b.get(next + "/chat?cursor=" + recent.path("nextCursor").asString()).body());
        assertThat(older.path("items").size()).isOne();
        assertThat(older.path("items").get(0).path("body").asString()).isEqualTo("새 대화 1");
        // A gap in global sequence numbers does not imply missing messages in this room.
        var burst = json.readTree(b.get(next + "/chat?after=" + head).body());
        assertThat(burst).isEqualTo(recent);
        String boundary = burst.path("nextCursor").asString();
        assertThat(json.readTree(b.get(next + "/chat?after=" + head + "&cursor=" + boundary).body())).isEqualTo(older);
        long lower = recent.path("items").get(3).path("sequence").asLong();
        assertThat(json.readTree(b.get(next + "/chat?after=" + lower).body()).path("items").size()).isEqualTo(3);
        jdbc.update("UPDATE memberships SET revoked_at = now() WHERE team_id = ? AND account_id = ?", pathId(team), accountId(b));
        assertError(b.get(teamRoom + "?after=" + teamHead), 404, "NOT_FOUND");
        assertError(b.get(teamRoom), 404, "NOT_FOUND");
        assertError(b.postWithKey(teamRoom, key, cb, secret), 404, "NOT_FOUND");
        assertThat(b.get(next + "/chat").statusCode()).isEqualTo(200);
        jdbc.update("UPDATE accounts SET deleted_at = now() WHERE id = ?", accountId(b));
        assertError(a.get(next + "/chat"), 404, "NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM friend_chat_messages WHERE friendship_id = ?",
                Integer.class, pathId(next))).isZero();
        assertThat(a.get(teamRoom).body()).contains("평소 팀 대화");
    }

    @Test
    void cheerReactionsArePersonalIdempotentAndDoNotResendNotifications() throws Exception {
        var author = signIn("cheer-author", "팀장");
        var target = signIn("cheer-target", "응원 받은 멤버");
        var peer = signIn("cheer-peer", "다른 멤버");
        String a = csrfToken(author), t = csrfToken(target), p = csrfToken(peer);
        String team = createTeamPath(author, a), board = team + "/board";
        assertThat(target.acceptInvitation(issue(author, team + "/invitations", a).token(), t).statusCode()).isEqualTo(200);
        assertThat(peer.acceptInvitation(issue(author, team + "/invitations", a).token(), p).statusCode()).isEqualTo(200);
        String targetId = ownMembershipId(target, team);
        String peerId = ownMembershipId(peer, team);
        var subscription = registerPush(target, t, pushBody("https://push.example.test/cheer-target"));
        changeBoard(author, board, a, """
                {"action":"cheer","target":"%s","phrase":"응원해요"}
                """.formatted(targetId));
        var cheer = readBoard(target, board).path("cheers").get(0);
        String id = cheer.path("id").asString();
        assertThat(cheer.path("target").asString()).isEqualTo(targetId);
        assertThat(cheer.path("author").asString()).isEqualTo(ownMembershipId(author, team));
        assertThat(cheer.path("canReact").asBoolean()).isTrue();
        assertThat(cheer.path("reacted").asBoolean()).isFalse();
        assertThat(cheer.path("reactionCount").asInt()).isZero();
        assertThat(readBoard(target, board + "?cheerId=" + id).path("linkedCheer")).isEqualTo(cheer);
        assertThat(readBoard(peer, board + "?cheerId=" + id).path("linkedCheer").isNull()).isTrue();
        assertThat(jdbc.update("UPDATE interaction_push SET pending=false WHERE subscription_id=? AND event_id=?",
                subscription, UUID.fromString(id))).isOne();

        String key = UUID.randomUUID().toString(), on = reaction(id, true), off = reaction(id, false);
        assertError(author.postWithKey(board, key, a, on), 403, "FORBIDDEN");
        assertError(target.postWithKey(board, key, null, on), 403, "CSRF_INVALID");
        assertError(target.postWithKey(board, key, t, reaction("invalid", true)), 400, "VALIDATION_FAILED");
        assertError(target.postWithKey(board, key, t, """
                {"action":"react","cheerId":"%s","reacted":"true"}
                """.formatted(id)), 400, "VALIDATION_FAILED");
        assertError(target.postWithKey(board, key, t, """
                {"action":"react","cheerId":"%s","reacted":true,"membershipId":"%s"}
                """.formatted(id, peerId)), 400, "VALIDATION_FAILED");
        // Reusing the rejected key with valid input must succeed. A successful key is bound to its payload.
        assertThat(target.postWithKey(board, key, t, on).statusCode()).isEqualTo(204);
        assertError(target.postWithKey(board, key, t, off), 409, "IDEMPOTENCY_KEY_REUSED");
        changeBoard(target, board, t, on);
        var otherView = readBoard(peer, board).path("cheers").get(0);
        assertThat(otherView.path("reactionCount").asInt()).isOne();
        assertThat(otherView.path("reacted").asBoolean()).isFalse();
        changeBoard(peer, board, p, on);
        var authorView = readBoard(author, board).path("cheers").get(0);
        assertThat(authorView.path("reactionCount").asInt()).isEqualTo(2);
        assertThat(authorView.path("canReact").asBoolean()).isFalse();
        assertThat(authorView.toString()).doesNotContain(peerId, accountId(peer).toString());
        assertThat(readBoard(target, board).path("cheers").get(0).path("reacted").asBoolean()).isTrue();
        changeBoard(target, board, t, off);
        changeBoard(target, board, t, off);
        assertThat(target.postWithKey(board, key, t, on).statusCode()).isEqualTo(204);
        var afterReplay = readBoard(target, board).path("cheers").get(0);
        assertThat(afterReplay.path("reactionCount").asInt()).isOne();
        assertThat(afterReplay.path("reacted").asBoolean()).isFalse();
        assertThat(readBoard(peer, board).path("cheers").get(0).path("reacted").asBoolean()).isTrue();
        assertThat(jdbc.queryForList("SELECT event_id FROM interaction_inbox WHERE scope_id=?",
                UUID.class, pathId(team))).containsExactly(UUID.fromString(id));
        assertThat(jdbc.queryForList("SELECT pending FROM interaction_push WHERE subscription_id=?",
                Boolean.class, subscription)).containsExactly(false);
        jdbc.update("UPDATE memberships SET revoked_at=now() WHERE id=?", UUID.fromString(peerId));
        assertError(peer.postWithKey(board, UUID.randomUUID().toString(), p, off), 404, "NOT_FOUND");
    }

    @Test
    void cheerLinksKeepLegacyMessagesAndSeoulTimeUntilTheThirtyDayCutoff() throws Exception {
        var author = signIn("cheer-history-author", "팀장");
        var target = signIn("cheer-history-target", "멤버");
        String a = csrfToken(author), t = csrfToken(target);
        String team = createTeamPath(author, a), board = team + "/board";
        assertThat(target.acceptInvitation(issue(author, team + "/invitations", a).token(), t).statusCode()).isEqualTo(200);
        String body = """
                {"action":"cheer","target":"%s","phrase":"%s"}
                """;
        String member = ownMembershipId(target, team);
        assertError(author.postWithKey(board, UUID.randomUUID().toString(), a, body.formatted(member, "고마워요")),
                400, "VALIDATION_FAILED");
        assertError(target.get(board + "?cheerId=invalid"), 400, "VALIDATION_FAILED");
        var day = LocalDate.now(SEOUL).plusDays(1);
        var sent = day.atTime(0, 1, 2).atZone(SEOUL).toInstant();
        when(clock.instant()).thenReturn(sent);
        changeBoard(author, board, a, body.formatted(member, "달성을 축하해요"));
        var cheer = readBoard(target, board).path("cheers").get(0);
        assertThat(cheer.path("phrase").asString()).isEqualTo("달성을 축하해요");
        assertThat(cheer.path("day").asString()).isEqualTo(day.toString());
        assertThat(Instant.parse(cheer.path("sentAt").asString())).isEqualTo(sent);
        String id = cheer.path("id").asString(), link = board + "?cheerId=" + id;
        jdbc.update("UPDATE team_cheers SET phrase='고마워요' WHERE id=?", UUID.fromString(id));
        var expires = sent.plus(Duration.ofDays(30));
        when(clock.instant()).thenReturn(expires.minusSeconds(1));
        var history = readBoard(target, link);
        assertThat(history.path("cheers").size()).isZero();
        assertThat(history.path("linkedCheer").path("phrase").asString()).isEqualTo("고마워요");
        changeBoard(target, board, t, reaction(id, true));
        assertThat(readBoard(target, link).path("linkedCheer").path("reacted").asBoolean()).isTrue();
        when(clock.instant()).thenReturn(expires);
        assertThat(readBoard(target, link).path("linkedCheer").isNull()).isTrue();
        assertError(target.postWithKey(board, UUID.randomUUID().toString(), t, reaction(id, false)), 404, "NOT_FOUND");
    }

    @Test
    void cheerSentToPartnerRevealsOnlyCountsToTheSendingLeaderWhileLinked() throws Exception {
        var sender = signIn("cheer-partner-sender", "보낸 팀장");
        var receiver = signIn("cheer-partner-receiver", "받은 팀장");
        var colleague = signIn("cheer-partner-peer", "보낸 팀원");
        String s = csrfToken(sender), r = csrfToken(receiver), c = csrfToken(colleague);
        String from = createTeamPath(sender, s), to = createTeamPath(receiver, r);
        String out = from + "/board", in = to + "/board";
        assertThat(receiver.write(to, "PATCH", r, "{\"name\":\"수신 팀\"}").statusCode()).isEqualTo(200);
        assertThat(colleague.acceptInvitation(issue(sender, from + "/invitations", s).token(), c).statusCode()).isEqualTo(200);
        assertThat(sender.acceptInvitation(issue(receiver, to + "/invitations", r).token(), s).statusCode()).isEqualTo(200);
        changeBoard(sender, out, s, "{\"action\":\"request\",\"partner\":\"%s\"}".formatted(pathId(to)));
        changeBoard(receiver, in, r, "{\"action\":\"accept\",\"partner\":\"%s\"}".formatted(pathId(from)));
        changeBoard(sender, out, s, """
                {"action":"send","partner":"%s","phrase":"응원해요"}
                """.formatted(pathId(to)));
        var received = readBoard(receiver, in).path("cheers").get(0);
        assertThat(received.path("partner").asString()).isEqualTo("초대 검증 팀");
        assertThat(received.path("author").isNull()).isTrue();
        String id = received.path("id").asString(), on = reaction(id, true);
        assertThat(readBoard(receiver, in + "?cheerId=" + id).path("linkedCheer")).isEqualTo(received);
        assertThat(readBoard(sender, in).path("cheers").get(0).path("canReact").asBoolean()).isFalse();
        assertError(sender.postWithKey(in, UUID.randomUUID().toString(), s, on), 403, "FORBIDDEN");
        assertError(colleague.postWithKey(in, UUID.randomUUID().toString(), c, on), 404, "NOT_FOUND");
        assertError(colleague.postWithKey(out, UUID.randomUUID().toString(), c, on), 404, "NOT_FOUND");
        changeBoard(receiver, in, r, on);
        var sent = readBoard(sender, out).path("sentCheers").get(0);
        assertThat(sent.path("id").asString()).isEqualTo(id);
        assertThat(sent.path("partner").asString()).isEqualTo("수신 팀");
        assertThat(sent.path("reactionCount").asInt()).isOne();
        assertThat(sent.path("canReact").asBoolean()).isFalse();
        assertThat(sent.path("author").isNull()).isTrue();
        assertThat(sent.path("target").isNull()).isTrue();
        assertThat(sent.toString()).doesNotContain(ownMembershipId(receiver, to), accountId(receiver).toString());
        assertThat(readBoard(colleague, out).path("sentCheers").size()).isZero();

        String transfer = from + "/leadership/transfer";
        assertThat(sender.postWithKey(transfer, UUID.randomUUID().toString(), s,
                transferWrite(ownMembershipId(colleague, from))).statusCode()).isEqualTo(200);
        assertThat(readBoard(sender, out).path("sentCheers").size()).isZero();
        assertThat(readBoard(colleague, out).path("sentCheers").size()).isZero();
        assertThat(colleague.postWithKey(transfer, UUID.randomUUID().toString(), c,
                transferWrite(ownMembershipId(sender, from))).statusCode()).isEqualTo(200);
        assertThat(readBoard(sender, out).path("sentCheers").size()).isOne();
        changeBoard(receiver, in, r, "{\"action\":\"unlink\",\"partner\":\"%s\"}".formatted(pathId(from)));
        assertThat(readBoard(sender, out).path("sentCheers").size()).isZero();
    }

    private String reaction(String id, boolean reacted) {
        return "{\"action\":\"react\",\"cheerId\":\"%s\",\"reacted\":%s}".formatted(id, reacted);
    }

    private JsonNode readBoard(Browser browser, String path) throws Exception {
        var response = browser.get(path);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        assertPrivateNoStore(response);
        return json.readTree(response.body());
    }

    private void changeBoard(Browser browser, String path, String csrf, String body) throws Exception {
        var response = browser.postWithKey(path, UUID.randomUUID().toString(), csrf, body);
        assertThat(response.statusCode()).as(response.body()).isEqualTo(204);
    }

    @Test
    void onlyOneSessionOfANewAccountCanClaimItsGuide() throws Exception {
        String path = "/api/me/first-guide";
        var first = signIn("guide-a", "첫 사용자");
        var otherDevice = signIn("guide-a", "다른 기기");
        var otherAccount = signIn("guide-b", "별도 사용자");
        assertError(new Browser().write(path, "POST", null, "{}"), 401, "AUTH_REQUIRED");
        assertError(first.write(path, "POST", null, "{}"), 403, "CSRF_INVALID");
        assertThat(json.readTree(first.get("/api/me").body()).path("guidePending").asBoolean()).isTrue();
        var claim = first.write(path, "POST", csrfToken(first), "{}");
        assertPrivateNoStore(claim);
        assertThat(claim.statusCode()).isEqualTo(200);
        assertThat(claim.body()).isEqualTo("true");
        assertThat(otherDevice.write(path, "POST", csrfToken(otherDevice), "{}").body()).isEqualTo("false");
        var again = signIn("guide-a", "재로그인");
        assertThat(json.readTree(again.get("/api/me").body()).path("guidePending").asBoolean()).isFalse();
        assertThat(otherAccount.write(path, "POST", csrfToken(otherAccount), "{}").body()).isEqualTo("true");
    }

    @Test
    void excludesBlackMangoThroughRefreshAndSuccessfulSignup() throws Exception {
        var browser = new Browser();
        browser.allowAnalytics();
        var entry = HttpRequest.newBuilder(app("/?utm_source=BlackMango&utm_campaign=open_beta"))
                .header("Sec-Fetch-Dest","document").header("User-Agent","Chrome").build();
        String totals = """
                SELECT (SELECT coalesce(sum(visits),0) FROM service_entries)
                     + (SELECT coalesce(sum(sessions+signups),0) FROM service_signup_days)
                     + (SELECT coalesce(sum(sessions+signups),0) FROM service_channel_days)
                     + (SELECT count(*) FROM service_channel_visitors)
                """;
        var before = jdbc.queryForObject(totals,Long.class);
        var landed = browser.client.send(entry,HttpResponse.BodyHandlers.discarding());
        assertThat(landed.statusCode()).isEqualTo(200);
        assertThat(landed.headers().allValues("set-cookie")).noneMatch(v -> v.contains("sr_visitor="));
        var refresh = HttpRequest.newBuilder(app("/")).header("Sec-Fetch-Dest","document")
                .header("User-Agent","Chrome").build();
        browser.client.send(refresh,HttpResponse.BodyHandlers.discarding());
        signIn(browser,"excluded-signup","제외 검증",landed.headers());
        browser.client.send(refresh,HttpResponse.BodyHandlers.discarding());
        browser.client.send(refresh,HttpResponse.BodyHandlers.discarding());
        assertThat(jdbc.queryForObject(totals,Long.class)).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_signup_channels WHERE account_id=?",
                Long.class,accountId(browser))).isZero();
        var next = browser.client.send(HttpRequest.newBuilder(app("/?utm_source=bing"))
                .header("Sec-Fetch-Dest","document").header("User-Agent","Chrome").build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(next.statusCode()).isEqualTo(200);
        assertThat(next.headers().allValues("set-cookie")).anyMatch(v -> v.contains("sr_visitor="));
        // The document may arrive before the success-only filter finishes its database writes.
        String visitors = "SELECT count(*) FROM service_channel_visitors WHERE channel='BING'";
        var deadline = Instant.now().plusSeconds(3);
        while (jdbc.queryForObject(visitors,Long.class) == 0 && Instant.now().isBefore(deadline)) Thread.sleep(25);
        assertThat(jdbc.queryForObject(visitors,Long.class)).isOne();
        assertThat(jdbc.queryForObject(totals,Long.class)).isEqualTo(before + 2);
    }

    @Test
    void countsSignupOnceAcrossRefreshAndExistingAccountLogin() throws Exception {
        var entry = HttpRequest.newBuilder(app("/?utm_source=naver&utm_medium=referral&utm_campaign=open_beta")).header("Sec-Fetch-Dest","document")
                .header("User-Agent","Chrome").build();
        var first = new Browser();
        var second = new Browser();
        String visits = "SELECT coalesce(sum(sessions),0) FROM service_signup_days";
        String signups = "SELECT coalesce(sum(signups),0) FROM service_signup_days";
        long before = jdbc.queryForObject(visits, Long.class);
        long converted = jdbc.queryForObject(signups, Long.class);
        for (Browser browser : List.of(first, second)) {
            browser.allowAnalytics();
            var landed = browser.client.send(entry, HttpResponse.BodyHandlers.discarding());
            assertThat(landed.statusCode()).isEqualTo(200);
            assertThat(browser.client.send(HttpRequest.newBuilder(app("/?utm_source=google"))
                    .header("Sec-Fetch-Dest","document").header("User-Agent","Chrome").build(),
                    HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(200);
            signIn(browser, "signup-subject", "가입 테스트", landed.headers());
            browser.client.send(entry, HttpResponse.BodyHandlers.discarding());
            browser.client.send(entry, HttpResponse.BodyHandlers.discarding());
        }
        assertThat(jdbc.queryForObject(visits, Long.class)).isEqualTo(before + 2);
        assertThat(jdbc.queryForObject(signups, Long.class)).isEqualTo(converted + 1);
        assertThat(jdbc.queryForObject("SELECT sum(sessions) FROM service_channel_days WHERE channel='NAVER'", Long.class)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT sum(signups) FROM service_channel_days WHERE channel='NAVER'", Long.class)).isOne();
        assertThat(jdbc.queryForObject("SELECT channel FROM service_signup_channels WHERE account_id=?",String.class,accountId(first))).isEqualTo("NAVER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM service_channel_visitors WHERE channel='NAVER'",Long.class)).isPositive();
    }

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

        assertThat(jdbc.queryForObject("SELECT max_inactive_interval FROM spring_session WHERE principal_name = ?",
                Integer.class, accountId)).isEqualTo(2592000);

        var second = signIn("repeat-subject", "변경된 Google 이름");
        var repeated = json.readTree(second.get("/api/me").body());
        assertThat(repeated.get("id").asString()).isEqualTo(accountId);
        assertThat(repeated.get("displayName").asString()).isEqualTo("스터디 멤버");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts WHERE oidc_issuer = ? AND oidc_subject = ?",
                Long.class, provider.origin(), "repeat-subject")).isEqualTo(1);
    }

    @Test
    void changesOnlyTheCurrentProfileAndShowsTheNameOnExistingMaterialsAndMemberships() throws Exception {
        var leader = signIn("profile-leader", "자료 작성자");
        var member = signIn("profile-member", "팀 멤버");
        String csrf = csrfToken(leader);
        UUID actor = accountId(leader);
        String team = createTeamPath(leader, csrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", csrf).token(), csrfToken(member))
                .statusCode()).isEqualTo(200);
        String originalMembership = membershipId(leader, team, 0);
        String meeting = createMeetingPath(leader, csrf, team, UNSCHEDULED_MEETING);
        var material = registerMaterial(leader, csrf, meeting, TEMPLATE_MATERIAL);
        assertThat(material.get("authorDisplayName").asString()).isEqualTo("자료 작성자");

        String body = "{\"displayName\":\"  새 이름 🌱  \"}";
        assertError(new Browser().write("/api/me", "PATCH", null, body), 401, "AUTH_REQUIRED");
        assertError(leader.write("/api/me", "PATCH", null, body), 403, "CSRF_INVALID");
        for (String invalid : List.of("{}", "{\"displayName\":\"   \"}", "{\"displayName\":17}",
                "{\"displayName\":\"이름\",\"id\":\"" + accountId(member) + "\"}",
                "{\"displayName\":\"" + "🌱".repeat(81) + "\"}")) {
            assertError(leader.write("/api/me", "PATCH", csrf, invalid), 400, "VALIDATION_FAILED");
        }
        var saved = leader.write("/api/me", "PATCH", csrf, body);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertPrivateNoStore(saved);
        assertThat(json.readTree(saved.body()).get("id").asString()).isEqualTo(actor.toString());
        assertThat(json.readTree(saved.body()).get("displayName").asString()).isEqualTo("새 이름 🌱");
        assertThat(json.readTree(member.get("/api/me").body()).get("displayName").asString()).isEqualTo("팀 멤버");

        var membership = json.readTree(member.get(team).body()).get("members").get(0);
        assertThat(membership.get("membershipId").asString()).isEqualTo(originalMembership);
        assertThat(membership.get("displayName").asString()).isEqualTo("새 이름 🌱");
        for (String path : List.of(team + "/materials", meeting)) {
            var data = json.readTree(member.get(path).body());
            var item = data.get(path.equals(meeting) ? "materials" : "items").get(0);
            assertThat(item.get("id")).isEqualTo(material.get("id"));
            assertThat(item.get("authorDisplayName").asString()).isEqualTo("새 이름 🌱");
        }
        var relogged = signIn("profile-leader", "Google의 갱신된 이름");
        assertThat(accountId(relogged)).isEqualTo(actor);
        assertThat(json.readTree(relogged.get("/api/me").body()).get("displayName").asString()).isEqualTo("새 이름 🌱");
        assertThat(jdbc.queryForMap("SELECT oidc_issuer, oidc_subject FROM accounts WHERE id = ?", actor))
                .containsEntry("oidc_issuer", provider.origin()).containsEntry("oidc_subject", "profile-leader");
    }

    @Test
    void changesTeamNameAndTransfersCurrentPermissionsWithAnIdempotentAudit() throws Exception {
        var leader = signIn("settings-leader", "기존 팀장");
        var member = signIn("settings-member", "새 팀장");
        var outsider = signIn("settings-outsider", "팀 외부인");
        String csrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String team = createTeamPath(leader, csrf);
        UUID teamId = UUID.fromString(team.substring(team.lastIndexOf('/') + 1));
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", csrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String ownId = membershipId(leader, team, 0);
        String targetId = membershipId(leader, team, 1);
        String transfer = team + "/leadership/transfer";
        String name = "{\"name\":\"  계정과 개인 계획  \"}";
        String body = transferWrite(targetId);
        String key = UUID.randomUUID().toString();

        assertError(member.write(team, "PATCH", memberCsrf, name), 403, "FORBIDDEN");
        assertError(outsider.write(team, "PATCH", outsiderCsrf, name), 404, "NOT_FOUND");
        assertError(member.postWithKey(transfer, key, memberCsrf, transferWrite(ownId)), 403, "FORBIDDEN");
        assertError(outsider.postWithKey(transfer, key, outsiderCsrf, body), 404, "NOT_FOUND");
        assertError(leader.postWithKey(transfer, key, null, body), 403, "CSRF_INVALID");
        assertError(leader.postWithKey(transfer, key, csrf, transferWrite(ownId)), 400, "VALIDATION_FAILED");
        assertError(leader.postWithKey(transfer, key, csrf, transferWrite(UUID.randomUUID().toString())),
                409, "VERSION_CONFLICT");

        var renamed = leader.write(team, "PATCH", csrf, name);
        assertThat(renamed.statusCode()).isEqualTo(200);
        assertPrivateNoStore(renamed);
        assertThat(json.readTree(renamed.body()).get("name").asString()).isEqualTo("계정과 개인 계획");
        assertThat(leader.write(team, "PATCH", csrf, name).statusCode()).isEqualTo(200);
        assertThat(json.readTree(member.get(team).body()).get("team").get("name").asString()).isEqualTo("계정과 개인 계획");

        String memberSession = member.sessionCookie();
        var saved = leader.postWithKey(transfer, key, csrf, body);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertPrivateNoStore(saved);
        var details = json.readTree(saved.body());
        assertThat(details.get("team").get("role").asString()).isEqualTo("MEMBER");
        assertThat(details.get("activeInvitationId").isNull()).isTrue();
        assertThat(details.get("members").get(0).get("membershipId").asString()).isEqualTo(targetId);
        assertThat(json.readTree(leader.postWithKey(transfer, key, csrf, body).body())).isEqualTo(details);
        assertError(leader.postWithKey(transfer, key, csrf, transferWrite(ownId)), 409, "IDEMPOTENCY_KEY_REUSED");
        assertError(leader.postWithKey(transfer, UUID.randomUUID().toString(), csrf, body), 403, "FORBIDDEN");
        assertError(leader.write(team, "PATCH", csrf, name), 403, "FORBIDDEN");
        assertError(leader.write(team + "/invitations", "POST", csrf, null), 403, "FORBIDDEN");
        assertThat(json.readTree(member.get(team).body()).get("team").get("role").asString()).isEqualTo("LEADER");
        assertThat(member.sessionCookie()).isEqualTo(memberSession);
        issue(member, team + "/invitations", memberCsrf);
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, previous_name, new_name FROM team_audit_events
                WHERE team_id = ? AND kind = 'NAME_CHANGED'
                """, teamId)).containsEntry("actor_id", accountId(leader)).containsEntry("previous_name", "초대 검증 팀")
                .containsEntry("new_name", "계정과 개인 계획");
        assertThat(jdbc.queryForMap("""
                SELECT actor_id, target_membership_id FROM team_audit_events
                WHERE team_id = ? AND kind = 'LEADER_TRANSFERRED'
                """, teamId)).containsEntry("actor_id", accountId(leader))
                .containsEntry("target_membership_id", UUID.fromString(targetId));
    }

    @Test
    void serializesCompetingTransfersAfterAuditFailureAndRejectsRemovedTargets() throws Exception {
        var leader = signIn("transfer-race-leader", "기존 팀장");
        var first = signIn("transfer-race-first", "첫째 멤버");
        var second = signIn("transfer-race-second", "둘째 멤버");
        var removed = signIn("transfer-race-removed", "제외할 멤버");
        String csrf = csrfToken(leader);
        String team = createTeamPath(leader, csrf);
        UUID teamId = UUID.fromString(team.substring(team.lastIndexOf('/') + 1));
        for (var member : List.of(first, second, removed)) {
            assertThat(member.acceptInvitation(issue(leader, team + "/invitations", csrf).token(), csrfToken(member))
                    .statusCode()).isEqualTo(200);
        }
        String leaderId = membershipId(leader, team, 0);
        String firstId = membershipId(leader, team, 1);
        String secondId = membershipId(leader, team, 2);
        String removedId = membershipId(leader, team, 3);
        String transfer = team + "/leadership/transfer";
        String key = UUID.randomUUID().toString();
        String firstBody = transferWrite(firstId);

        assertThat(leader.write(team + "/members/" + removedId, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        assertError(leader.postWithKey(transfer, key, csrf, transferWrite(removedId)), 409, "VERSION_CONFLICT");
        jdbc.execute("ALTER TABLE team_audit_events ADD CONSTRAINT reject_test_transfer CHECK (team_id <> '" + teamId + "')");
        try {
            assertError(leader.postWithKey(transfer, key, csrf, firstBody), 500, "SERVER_ERROR");
            assertThat(jdbc.queryForList("""
                    SELECT id::text FROM memberships WHERE team_id = ? AND role = 'LEADER' AND revoked_at IS NULL
                    """, String.class, teamId)).containsExactly(leaderId);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM team_audit_events WHERE team_id = ?", Long.class, teamId))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE request_key = ?",
                    Long.class, UUID.fromString(key))).isZero();
        } finally {
            jdbc.execute("ALTER TABLE team_audit_events DROP CONSTRAINT reject_test_transfer");
        }

        CompletableFuture<HttpResponse<String>> firstTransfer;
        CompletableFuture<HttpResponse<String>> competing;
        CompletableFuture<HttpResponse<String>> replay;
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM teams WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, teamId);
                lock.executeQuery().close();
            }
            firstTransfer = leader.postWithKeyAsync(transfer, key, csrf, firstBody);
            awaitTeamLockWaiters(1);
            competing = leader.postWithKeyAsync(transfer, UUID.randomUUID().toString(), csrf, transferWrite(secondId));
            awaitTeamLockWaiters(2);
            replay = leader.postWithKeyAsync(transfer, key, csrf, firstBody);
            awaitTeamLockWaiters(3);
            connection.commit();
        }
        assertThat(firstTransfer.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertError(competing.get(10, TimeUnit.SECONDS), 403, "FORBIDDEN");
        assertThat(replay.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForList("""
                SELECT id::text FROM memberships WHERE team_id = ? AND role = 'LEADER' AND revoked_at IS NULL
                """, String.class, teamId)).containsExactly(firstId);
        assertThat(jdbc.queryForList("SELECT target_membership_id::text FROM team_audit_events WHERE team_id = ?",
                String.class, teamId)).containsExactly(firstId);
    }

    private String transferWrite(String membershipId) {
        return json.createObjectNode().put("membershipId", membershipId).toString();
    }

    @Test
    void onlyPlainUntrackedNavigationsCanReuseStaticHomeDocuments() throws Exception {
        var guest = new Browser();
        var request = HttpRequest.newBuilder(app("/")).header("Sec-Fetch-Dest", "document")
                .header("User-Agent", "Chrome").build();
        for (var cookie : List.of("", "sr_analytics_v1=no")) {
            var document = cookie.isEmpty() ? request : HttpRequest.newBuilder(request, (k, v) -> true)
                    .header("Cookie", cookie).build();
            var result = guest.client.send(document, HttpResponse.BodyHandlers.ofString());
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.body()).isEqualTo(guest.get("/index.html").body());
            assertThat(result.headers().allValues("Set-Cookie")).isEmpty();
            assertThat(result.headers().firstValue("Cache-Control").orElseThrow())
                    .contains("private", "max-age=60", "must-revalidate");
            assertThat(result.headers().allValues("Vary").toString()).contains("Cookie", "Authorization");
            assertThat(result.headers().allValues("Server-Timing")).contains("guest-home");
        }
        for (var path : List.of("/?login=failed", "/?utm_source=other", "/index.html", "/today", "/planner", "/invite", "/teams")) {
            var other = HttpRequest.newBuilder(app(path)).header("Sec-Fetch-Dest", "document").build();
            var result = guest.client.send(other, HttpResponse.BodyHandlers.discarding());
            assertThat(result.statusCode()).as(path).isEqualTo(200);
            assertThat(result.headers().allValues("Server-Timing")).as(path).doesNotContain("guest-home");
            assertThat(result.headers().firstValue("Cache-Control").orElseThrow()).as(path).contains("no-store");
        }
        var member = signIn("shell-member", "로그인 사용자");
        var consented = new Browser();
        consented.allowAnalytics();
        for (var browser : List.of(member, consented)) {
            var response = browser.client.send(request, HttpResponse.BodyHandlers.discarding());
            assertThat(response.headers().allValues("Server-Timing")).doesNotContain("guest-home");
            assertThat(response.headers().allValues("Server-Timing").contains("app")).isEqualTo(browser == member);
            assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        }
        assertError(guest.get("/api/me"), 401, "AUTH_REQUIRED");
        assertThat(member.todayEntry().headers().firstValue("Cache-Control").orElseThrow()).contains("private", "no-store");
        var navigation = HttpRequest.newBuilder(request, (k, v) -> true).header("Sec-Fetch-Mode", "navigate").build();
        var shell = member.client.send(navigation, HttpResponse.BodyHandlers.ofString());
        assertThat(shell.body()).isEqualTo(guest.get("/index.html").body());
        assertThat(shell.headers().firstValue("Cache-Control").orElseThrow()).contains("private", "max-age=30", "must-revalidate");
        assertThat(shell.headers().allValues("Vary").toString()).contains("Cookie", "Authorization", "DNT", "Sec-GPC");
        assertThat(shell.headers().allValues("Set-Cookie")).isEmpty();
        var tagged = HttpRequest.newBuilder(navigation, (k, v) -> true).uri(app("/?utm_source=test")).build();
        assertThat(member.client.send(tagged, HttpResponse.BodyHandlers.discarding())
                .headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
        member.allowAnalytics();
        assertThat(member.client.send(navigation, HttpResponse.BodyHandlers.discarding())
                .headers().firstValue("Cache-Control").orElseThrow()).contains("no-store");
    }

    @Test
    void demoIsAStaticPageAndDoesNotGrantOrReplaceASession() throws Exception {
        var anonymous = new Browser();
        var demo = anonymous.get("/demo.html");
        assertThat(demo.statusCode()).isEqualTo(200);
        assertThat(demo.headers().firstValue("Cache-Control").orElseThrow())
                .contains("private", "max-age=60", "must-revalidate").doesNotContain("immutable");
        assertThat(demo.headers().allValues("Vary").toString()).contains("Accept-Encoding");
        assertThat(demo.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/html");
        assertThat(demo.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(demo.body()).isNotEqualTo(anonymous.get("/index.html").body());
        var linked = anonymous.get("/demo-app.html");
        assertThat(linked.statusCode()).isEqualTo(200);
        assertThat(linked.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/html");
        assertThat(linked.headers().firstValue("Cache-Control").orElseThrow())
                .contains("private", "max-age=60", "must-revalidate").doesNotContain("immutable");
        assertThat(linked.headers().allValues("Set-Cookie")).isEmpty();
        assertThat(linked.body()).isNotEqualTo(demo.body()).isNotEqualTo(anonymous.get("/index.html").body());
        assertError(anonymous.get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(anonymous.get("/api/today"), 401, "AUTH_REQUIRED");
        assertError(anonymous.write("/api/planner/tasks", "POST", null, "{}"), 401, "AUTH_REQUIRED");

        var member = signIn("demo-visitor", "기존 사용자");
        var before = accountId(member);
        assertThat(member.get("/demo.html").body()).isEqualTo(demo.body());
        assertThat(accountId(member)).isEqualTo(before);
    }

    @Test
    void requiresLoginAndRejectsExpiredSessions() throws Exception {
        var anonymous = new Browser();
        assertError(anonymous.get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(anonymous.get("/api/friends/entry"), 401, "AUTH_REQUIRED");
        assertError(anonymous.get("/api/csrf"), 401, "AUTH_REQUIRED");
        assertError(anonymous.postLogout(null), 401, "AUTH_REQUIRED");

        var expired = signIn("expired-subject", "세션 만료 테스트");
        String accountId = json.readTree(expired.get("/api/me").body()).get("id").asString();
        assertThat(jdbc.update("""
                UPDATE spring_session SET last_access_time = 0, expiry_time = 0 WHERE principal_name = ?
                """, accountId)).isEqualTo(1);
        assertError(expired.get("/api/me"), 401, "AUTH_REQUIRED");
        assertError(expired.get("/api/friends/entry"), 401, "AUTH_REQUIRED");
        assertError(expired.postLogout("expired"), 401, "AUTH_REQUIRED");
    }

    @Test
    void cachedWriteTokenRequiresTheCurrentAccountAndCurrentDatabaseAttribute() throws Exception {
        var browser = signIn("binding-a", "사용자");
        var token = json.readTree(browser.get("/api/csrf").body());
        String viewer = accountId(browser).toString();
        assertThat(token.get("viewer").asString()).isEqualTo(viewer);
        var write = browser.writeRequest("/api/me/first-guide", "POST", token.get("token").asString(), "{}");
        assertError(browser.client.send(write.setHeader("X-Expected-Account", UUID.randomUUID().toString()).build(),
                HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
        var request = write.setHeader("X-Expected-Account", viewer).build();
        var other = signIn("binding-b", "다른 사용자");
        assertError(other.client.send(request, HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
        assertThat(json.readTree(other.get("/api/me").body()).path("guidePending").asBoolean()).isTrue();
        assertError(other.client.send(write.setHeader("X-Expected-Account", accountId(other).toString()).build(),
                HttpResponse.BodyHandlers.ofString()), 403, "CSRF_INVALID");
        assertThat(browser.client.send(request, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("true");
        assertThat(browser.client.send(request, HttpResponse.BodyHandlers.ofString()).body()).isEqualTo("false");
        assertThat(jdbc.update("""
                DELETE FROM spring_session_attributes a USING spring_session s
                WHERE s.primary_id = a.session_primary_id AND s.principal_name = ?
                  AND a.attribute_name = 'SPRING_SECURITY_CONTEXT'
                """, viewer)).isOne();
        assertError(browser.get("/api/me"), 401, "AUTH_REQUIRED");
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
        assertThat(logout.headers().allValues("set-cookie")).anySatisfy(cookie ->
                assertThat(cookie).contains("SESSION=", "Max-Age=0"));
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
    @ExtendWith(OutputCaptureExtension.class)
    void validatesPushRegistrationAndKeepsCredentialsOutOfResponsesAndTraceLogs(CapturedOutput output) throws Exception {
        var browser = signIn("push-input", "푸시 등록");
        String csrf = csrfToken(browser);
        String endpoint = "https://push.example.test/opaque-input-secret?token=private-endpoint";
        String body = pushBody(endpoint);
        var anonymous = new Browser();
        assertError(anonymous.get("/api/push/config"), 401, "AUTH_REQUIRED");
        assertError(anonymous.write(PUSH_SUBSCRIPTIONS, "POST", null, body), 401, "AUTH_REQUIRED");
        var config = browser.get("/api/push/config");
        assertThat(config.statusCode()).isEqualTo(200);
        assertPrivateNoStore(config);
        assertThat(json.readTree(config.body()).asObject())
                .isEqualTo(json.createObjectNode().put("publicKey", VAPID_PUBLIC_KEY));
        assertError(browser.write(PUSH_SUBSCRIPTIONS, "POST", null, body), 403, "CSRF_INVALID");

        var mvcLog = (Logger) LoggerFactory.getLogger("org.springframework.web.servlet.mvc.method.annotation");
        var jdbcLog = (Logger) LoggerFactory.getLogger("org.springframework.jdbc.core");
        Level previousMvc = mvcLog.getLevel();
        Level previousJdbc = jdbcLog.getLevel();
        mvcLog.setLevel(Level.TRACE);
        jdbcLog.setLevel(Level.TRACE);
        UUID id;
        try {
            for (String invalid : List.of(
                    pushBody("http://push.example.test/path"), pushBody("https:///no-host"),
                    pushBody("https://user:password@push.example.test/path"),
                    pushBody("https://push.example.test/path#fragment"),
                    body.replace(PUSH_AUTH, "invalid+base64"),
                    body.replace(PUSH_AUTH, "eA"),
                    body.replace(PUSH_PUBLIC_KEY, "BA" + "A".repeat(85)),
                    body.substring(0, body.length() - 1))) {
                var response = browser.write(PUSH_SUBSCRIPTIONS, "POST", csrf, invalid);
                assertError(response, 400, "VALIDATION_FAILED");
                assertThat(response.body()).doesNotContain(endpoint, PUSH_PUBLIC_KEY, PUSH_AUTH, invalid);
            }
            var registered = browser.write(PUSH_SUBSCRIPTIONS, "POST", csrf, body);
            assertThat(registered.statusCode()).isEqualTo(201);
            assertPrivateNoStore(registered);
            id = UUID.fromString(json.readTree(registered.body()).get("id").asString());
            assertThat(json.readTree(registered.body()).asObject())
                    .isEqualTo(json.createObjectNode().put("id", id.toString()));
            var retry = browser.write(PUSH_SUBSCRIPTIONS, "POST", csrf, body.replace(PUSH_AUTH, PUSH_AUTH + "=="));
            assertThat(retry.statusCode()).isEqualTo(200);
            assertThat(retry.body()).isEqualTo(registered.body());
        } finally {
            mvcLog.setLevel(previousMvc);
            jdbcLog.setLevel(previousJdbc);
        }
        assertThat(output.getAll()).doesNotContain(endpoint, PUSH_PUBLIC_KEY, PUSH_AUTH);
        var stored = jdbc.queryForMap("""
                SELECT endpoint, p256dh, auth, endpoint_digest, revoked_at, updated_at
                FROM push_subscriptions WHERE id = ?
                """, id);
        assertThat(stored).containsEntry("endpoint", endpoint).containsEntry("p256dh", PUSH_PUBLIC_KEY)
                .containsEntry("auth", PUSH_AUTH + "==").containsEntry("revoked_at", null);
        assertThat((byte[]) stored.get("endpoint_digest"))
                .isEqualTo(MessageDigest.getInstance("SHA-256").digest(endpoint.getBytes(StandardCharsets.UTF_8)));
        assertThat(stored.get("updated_at")).isNotNull();
    }

    @Test
    void concurrentlyRegistersOneEndpointAcrossSessionsAndKeepsItsOwner() throws Exception {
        var first = signIn("push-retry-owner", "푸시 소유자");
        var second = signIn("push-retry-owner", "푸시 소유자");
        var outsider = signIn("push-retry-outsider", "다른 계정");
        String endpoint = "https://push.example.test/concurrent-retry";
        String body = pushBody(endpoint);
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        var pendingFirst = first.writeAsync(PUSH_SUBSCRIPTIONS, "POST", firstCsrf, body);
        var pendingSecond = second.writeAsync(PUSH_SUBSCRIPTIONS, "POST", secondCsrf, body);
        var resultFirst = pendingFirst.get(10, TimeUnit.SECONDS);
        var resultSecond = pendingSecond.get(10, TimeUnit.SECONDS);
        assertThat(List.of(resultFirst.statusCode(), resultSecond.statusCode())).containsExactlyInAnyOrder(200, 201);
        assertThat(resultFirst.body()).isEqualTo(resultSecond.body());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE endpoint = ?",
                Long.class, endpoint)).isEqualTo(1);

        String outsiderCsrf = csrfToken(outsider);
        var conflict = outsider.write(PUSH_SUBSCRIPTIONS, "POST", outsiderCsrf, body);
        assertError(conflict, 409, "PUSH_ENDPOINT_CONFLICT");
        assertThat(conflict.body()).doesNotContain(endpoint, PUSH_PUBLIC_KEY, PUSH_AUTH, resultFirst.body());
        String path = PUSH_SUBSCRIPTIONS + "/" + json.readTree(resultFirst.body()).get("id").asString();
        assertError(outsider.write(path, "DELETE", outsiderCsrf, null), 404, "NOT_FOUND");
        assertError(first.write(path, "DELETE", null, null), 403, "CSRF_INVALID");
        assertError(first.write(PUSH_SUBSCRIPTIONS + "/bad-id", "DELETE", firstCsrf, null), 400, "VALIDATION_FAILED");
    }

    @Test
    void logsOutOnlyTheCurrentDeviceAndRequiresANewEndpointAfterAccountSwitch() throws Exception {
        var switching = signIn("push-two-devices", "첫 계정");
        var otherDevice = signIn("push-two-devices", "첫 계정");
        String firstCsrf = csrfToken(switching);
        String otherCsrf = csrfToken(otherDevice);
        String originalBody = pushBody("https://push.example.test/switching-device");
        UUID firstId = registerPush(switching, firstCsrf, originalBody);
        UUID otherId = registerPush(otherDevice, otherCsrf, pushBody("https://push.example.test/other-device"));
        assertError(switching.postLogout("wrong-token"), 403, "CSRF_INVALID");
        assertThat(pushRevokedAt(firstId)).isNull();
        assertThat(switching.postLogout(firstCsrf).statusCode()).isEqualTo(204);
        assertThat(pushRevokedAt(firstId)).isNotNull();
        assertThat(pushRevokedAt(otherId)).isNull();
        assertThat(otherDevice.get("/api/me").statusCode()).isEqualTo(200);

        signIn(switching, "push-switched-account", "둘째 계정");
        String switchedCsrf = csrfToken(switching);
        assertError(switching.write(PUSH_SUBSCRIPTIONS, "POST", switchedCsrf, originalBody),
                409, "PUSH_ENDPOINT_CONFLICT");
        UUID replacementId = registerPush(switching, switchedCsrf,
                pushBody("https://push.example.test/replacement-device"));
        String replacementPath = PUSH_SUBSCRIPTIONS + "/" + replacementId;
        assertThat(switching.write(replacementPath, "DELETE", switchedCsrf, null).statusCode()).isEqualTo(204);
        Timestamp revokedAt = pushRevokedAt(replacementId);
        assertThat(revokedAt).isNotNull();
        assertThat(switching.write(replacementPath, "DELETE", switchedCsrf, null).statusCode()).isEqualTo(204);
        assertThat(pushRevokedAt(replacementId)).isEqualTo(revokedAt);
        assertThat(pushRevokedAt(otherId)).isNull();
        var restored = otherDevice.write(PUSH_SUBSCRIPTIONS, "POST", otherCsrf, originalBody);
        assertThat(restored.statusCode()).isEqualTo(200);
        assertThat(json.readTree(restored.body()).get("id").asString()).isEqualTo(firstId.toString());
        assertThat(pushRevokedAt(firstId)).isNull();
    }

    @Test
    void checksOnlyOwnedActiveDevicesAndRevokesAStoredDeviceAfterSigningInAgain() throws Exception {
        var original = signIn("push-device-status", "기기 사용자");
        var otherDevice = signIn("push-device-status", "기기 사용자");
        var outsider = signIn("push-device-status-other", "다른 계정");
        UUID originalId = registerPush(original, csrfToken(original),
                pushBody("https://push.example.test/device-status-original"));
        UUID otherId = registerPush(otherDevice, csrfToken(otherDevice),
                pushBody("https://push.example.test/device-status-other"));
        String path = PUSH_SUBSCRIPTIONS + "/" + originalId;
        var active = original.get(path);
        assertThat(active.statusCode()).isEqualTo(204);
        assertThat(active.body()).isEmpty();
        assertPrivateNoStore(active);
        assertError(outsider.get(path), 404, "NOT_FOUND");
        assertThat(outsider.postLogout(csrfToken(outsider), originalId).statusCode()).isEqualTo(204);
        assertThat(pushRevokedAt(originalId)).isNull();

        var signedInAgain = signIn("push-device-status", "기기 사용자");
        assertThat(signedInAgain.postLogout(csrfToken(signedInAgain), originalId).statusCode()).isEqualTo(204);
        assertError(otherDevice.get(path), 404, "NOT_FOUND");
        assertThat(otherDevice.get(PUSH_SUBSCRIPTIONS + "/" + otherId).statusCode()).isEqualTo(204);
    }

    @Test
    void keepsTheSessionAndSubscriptionWhenLogoutRevocationFailsAndAllowsARetry() throws Exception {
        var browser = signIn("push-logout-retry", "로그아웃 재시도");
        String csrf = csrfToken(browser);
        String body = pushBody("https://push.example.test/logout-retry");
        UUID id = registerPush(browser, csrf, body);
        jdbc.execute("""
                ALTER TABLE push_subscriptions ADD CONSTRAINT test_reject_push_revocation
                CHECK (id <> '%s' OR revoked_at IS NULL)
                """.formatted(id));
        try {
            assertError(browser.postLogout(csrf), 500, "SERVER_ERROR");
            assertThat(browser.get("/api/me").statusCode()).isEqualTo(200);
            assertThat(pushRevokedAt(id)).isNull();
            assertThat(browser.write(PUSH_SUBSCRIPTIONS, "POST", csrf, body).statusCode()).isEqualTo(200);
        } finally {
            jdbc.execute("ALTER TABLE push_subscriptions DROP CONSTRAINT test_reject_push_revocation");
        }
        assertThat(browser.postLogout(csrf).statusCode()).isEqualTo(204);
        assertThat(pushRevokedAt(id)).isNotNull();
    }

    private String pushBody(String endpoint) {
        return json.writeValueAsString(Map.of("endpoint", endpoint,
                "keys", Map.of("p256dh", PUSH_PUBLIC_KEY, "auth", PUSH_AUTH)));
    }

    private UUID registerPush(Browser browser, String csrf, String body) throws Exception {
        var response = browser.write(PUSH_SUBSCRIPTIONS, "POST", csrf, body);
        assertThat(response.statusCode()).isEqualTo(201);
        return UUID.fromString(json.readTree(response.body()).get("id").asString());
    }

    private Timestamp pushRevokedAt(UUID id) {
        return jdbc.queryForObject("SELECT revoked_at FROM push_subscriptions WHERE id = ?", Timestamp.class, id);
    }

    @Test
    void schedulesOnlyTheOptedInMembersDevicesAndUsesTheLatestFutureStart() throws Exception {
        var leader = signIn("reminder-schedule-leader", "팀장");
        var member = signIn("reminder-schedule-member", "멤버");
        var secondDevice = signIn("reminder-schedule-member", "멤버");
        var outsider = signIn("reminder-schedule-outsider", "외부인");
        String leaderCsrf = csrfToken(leader);
        String csrf = csrfToken(member);
        String secondCsrf = csrfToken(secondDevice);
        var now = Instant.parse("2030-01-01T10:00:00Z");
        when(clock.instant()).thenReturn(now);
        String team = createTeamPath(leader, leaderCsrf);
        String meeting = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        var invitation = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invitation.token(), csrf).statusCode()).isEqualTo(200);
        assertThat(reminderEnabled(member, meeting)).isFalse();
        assertError(outsider.write(meeting + "/reminder", "PUT", csrfToken(outsider), REMINDER_ON), 404, "NOT_FOUND");
        assertError(new Browser().write(meeting + "/reminder", "PUT", null, REMINDER_ON), 401, "AUTH_REQUIRED");
        assertError(member.write(meeting + "/reminder", "PUT", null, REMINDER_ON), 403, "CSRF_INVALID");
        assertError(member.write(meeting + "/reminder", "PUT", csrf, "{\"enabled\":\"true\"}"), 400,
                "VALIDATION_FAILED");
        assertError(member.write(team + "/meetings/" + UUID.randomUUID() + "/reminder", "PUT", csrf, REMINDER_ON),
                404, "NOT_FOUND");

        var first = registerPush(member, csrf, pushBody("https://push.example.test/reminder-scheduled-first"));
        registerPush(leader, leaderCsrf, pushBody("https://push.example.test/reminder-scheduled-leader"));
        setReminder(member, csrf, meeting, true);
        assertThat(reminderEnabled(secondDevice, meeting)).isTrue();
        assertThat(reminderEnabled(leader, meeting)).isFalse();
        assertThat(reminderJobs(meeting)).isEmpty();

        String start = "2030-01-01T11:00:00Z";
        updateSchedule(leader, leaderCsrf, meeting, scheduleWrite(start, null, 1));
        var firstJob = reminderJobs(meeting).getFirst();
        assertThat(firstJob.subscriptionId()).isEqualTo(first);
        assertThat(firstJob.revision()).isEqualTo(2);
        assertThat(firstJob.readyAt()).isEqualTo(Instant.parse("2030-01-01T10:50:00Z"));
        assertThat(firstJob.readyAt()).isAfter(now);
        updateSchedule(leader, leaderCsrf, meeting, scheduleWrite(start, "https://meet.example.test/new", 2));
        assertThat(reminderJobs(meeting)).containsExactly(firstJob);

        var insideWindow = Instant.parse("2030-01-01T12:55:00Z");
        when(clock.instant()).thenReturn(insideWindow);
        String movedStart = "2030-01-01T13:00:00Z";
        updateSchedule(leader, leaderCsrf, meeting, scheduleWrite(movedStart, null, 3));
        var second = registerPush(secondDevice, secondCsrf, pushBody("https://push.example.test/reminder-scheduled-second"));
        setReminder(member, csrf, meeting, true);
        var jobs = reminderJobs(meeting);
        assertThat(jobs).filteredOn(job -> job.revision() == 2).singleElement()
                .satisfies(job -> {
                    assertThat(job.id()).isEqualTo(firstJob.id());
                    assertThat(job.status()).isEqualTo("CANCELED");
                });
        assertThat(jobs).filteredOn(job -> job.revision() == 3 && job.status().equals("PENDING"))
                .extracting(ReminderJob::subscriptionId).containsExactlyInAnyOrder(first, second);
        assertThat(jobs).filteredOn(job -> job.revision() == 3).allSatisfy(job -> {
            assertThat(job.dueAt()).isEqualTo(Instant.parse("2030-01-01T12:50:00Z"));
            assertThat(job.readyAt()).isBefore(insideWindow);
        });

        when(clock.instant()).thenReturn(Instant.parse(movedStart));
        assertError(member.write(meeting + "/reminder", "PUT", csrf, REMINDER_ON), 409, "INVALID_MEETING_STATE");
        var lateDevice = signIn("reminder-schedule-member", "멤버");
        registerPush(lateDevice, csrfToken(lateDevice), pushBody("https://push.example.test/reminder-scheduled-late"));
        assertThat(reminderJobs(meeting)).isEqualTo(jobs);
        assertThat(leader.write(meeting + "/cancel", "POST", leaderCsrf, versionWrite(4)).statusCode()).isEqualTo(200);
        assertThat(reminderJobs(meeting)).extracting(ReminderJob::status).containsOnly("CANCELED");
        assertError(member.write(meeting + "/reminder", "PUT", csrf, REMINDER_ON), 409, "INVALID_MEETING_STATE");
        setReminder(member, csrf, meeting, false);
        assertThat(reminderEnabled(member, meeting)).isFalse();
    }

    @Test
    void revivesCanceledJobsWithoutResendingAcceptedJobsAndCancelsForDevicesAndFinalization() throws Exception {
        var owner = signIn("reminder-revive", "팀장");
        var secondDevice = signIn("reminder-revive", "팀장");
        var thirdDevice = signIn("reminder-revive", "팀장");
        String csrf = csrfToken(owner);
        String csrfSecond = csrfToken(secondDevice);
        String csrfThird = csrfToken(thirdDevice);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T10:00:00Z"));
        String team = createTeamPath(owner, csrf);
        String meeting = createMeetingPath(owner, csrf, team, UNSCHEDULED_MEETING);
        updateSchedule(owner, csrf, meeting, scheduleWrite("2030-01-01T10:05:00Z", null, 1));
        setReminder(owner, csrf, meeting, true);
        var first = registerPush(owner, csrf, pushBody("https://push.example.test/reminder-revive-first"));
        String secondBody = pushBody("https://push.example.test/reminder-revive-second");
        var second = registerPush(secondDevice, csrfSecond, secondBody);
        var third = registerPush(thirdDevice, csrfThird, pushBody("https://push.example.test/reminder-revive-third"));
        var acceptedAt = Timestamp.from(Instant.parse("2030-01-01T10:01:00Z"));
        jdbc.update("""
                UPDATE reminder_jobs SET status = 'ACCEPTED', provider_accepted_at = ? WHERE subscription_id = ?
                """, acceptedAt, first);
        jdbc.update("""
                UPDATE reminder_jobs SET status = 'SENDING', lease_until = ?, claim_token = ?
                WHERE subscription_id = ?
                """, acceptedAt, UUID.randomUUID(), third);
        var secondJob = reminderJob(meeting, second);
        setReminder(owner, csrf, meeting, false);
        assertThat(reminderJob(meeting, second).status()).isEqualTo("CANCELED");
        var canceledClaim = jdbc.queryForMap("""
                SELECT status, lease_until, claim_token FROM reminder_jobs WHERE subscription_id = ?
                """, third);
        assertThat(canceledClaim).containsEntry("status", "CANCELED")
                .containsEntry("lease_until", null).containsEntry("claim_token", null);
        setReminder(owner, csrf, meeting, true);
        assertThat(reminderJob(meeting, second)).isEqualTo(secondJob);
        assertThat(reminderJob(meeting, first).status()).isEqualTo("ACCEPTED");
        assertThat(jdbc.queryForObject("SELECT provider_accepted_at FROM reminder_jobs WHERE subscription_id = ?",
                Timestamp.class, first)).isEqualTo(acceptedAt);

        assertThat(secondDevice.write(PUSH_SUBSCRIPTIONS + "/" + second, "DELETE", csrfSecond, null).statusCode())
                .isEqualTo(204);
        assertThat(reminderJob(meeting, second).status()).isEqualTo("CANCELED");
        assertThat(reminderJob(meeting, third).status()).isEqualTo("PENDING");
        assertThat(secondDevice.write(PUSH_SUBSCRIPTIONS, "POST", csrfSecond, secondBody).statusCode()).isEqualTo(200);
        assertThat(reminderJob(meeting, second)).isEqualTo(secondJob);
        assertThat(thirdDevice.postLogout(csrfThird).statusCode()).isEqualTo(204);
        assertThat(reminderJob(meeting, third).status()).isEqualTo("CANCELED");
        assertThat(reminderJob(meeting, second).status()).isEqualTo("PENDING");

        var finalized = owner.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), csrf,
                finalizationWrite(2, "예약이 있던 회차 마무리", List.of(), ""));
        assertThat(finalized.statusCode()).isEqualTo(201);
        assertThat(reminderJob(meeting, second).status()).isEqualTo("CANCELED");
        assertThat(reminderJob(meeting, first).status()).isEqualTo("ACCEPTED");
        String next = team + "/meetings/" + json.readTree(finalized.body()).get("nextMeeting").get("id").asString();
        assertThat(reminderEnabled(owner, next)).isFalse();
        assertThat(reminderJobs(next)).isEmpty();
        assertError(owner.write(meeting + "/reminder", "PUT", csrf, REMINDER_ON), 409, "INVALID_MEETING_STATE");
    }

    @Test
    void cancelsOnlyTheRemovedOrLeavingMembersJobsAndRequiresNewOptInAfterRejoining() throws Exception {
        var leader = signIn("reminder-removal-leader", "팀장");
        var member = signIn("reminder-removal-member", "멤버");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T10:00:00Z"));
        String team = createTeamPath(leader, leaderCsrf);
        var invitation = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invitation.token(), memberCsrf).statusCode()).isEqualTo(200);
        String membership = team + "/members/" + membershipId(member, team, 1);
        String meeting = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        updateSchedule(leader, leaderCsrf, meeting, scheduleWrite("2030-01-01T11:00:00Z", null, 1));
        var leaderDevice = registerPush(leader, leaderCsrf, pushBody("https://push.example.test/reminder-removal-leader"));
        var memberDevice = registerPush(member, memberCsrf, pushBody("https://push.example.test/reminder-removal-member"));
        setReminder(leader, leaderCsrf, meeting, true);
        setReminder(member, memberCsrf, meeting, true);
        assertThat(leader.write(membership, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(reminderJob(meeting, memberDevice).status()).isEqualTo("CANCELED");
        assertThat(reminderJob(meeting, leaderDevice).status()).isEqualTo("PENDING");
        assertError(member.write(meeting + "/reminder", "PUT", memberCsrf, REMINDER_ON), 404, "NOT_FOUND");
        assertError(member.get(meeting), 404, "NOT_FOUND");
        var rejoin = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(rejoin.token(), memberCsrf).statusCode()).isEqualTo(200);
        assertThat(reminderEnabled(member, meeting)).isFalse();
        setReminder(member, memberCsrf, meeting, true);
        assertThat(reminderJob(meeting, memberDevice).status()).isEqualTo("PENDING");
        assertThat(member.write(membership, "DELETE", memberCsrf, null).statusCode()).isEqualTo(204);
        assertThat(reminderJob(meeting, memberDevice).status()).isEqualTo("CANCELED");
        assertThat(reminderJob(meeting, leaderDevice).status()).isEqualTo("PENDING");
    }

    @Test
    void concurrentReminderWritesAndDeviceRegistrationUseOnlyTheLatestSchedule() throws Exception {
        var first = signIn("reminder-race", "팀장");
        var second = signIn("reminder-race", "팀장");
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T10:00:00Z"));
        String team = createTeamPath(first, firstCsrf);
        String meeting = createMeetingPath(first, firstCsrf, team, UNSCHEDULED_MEETING);
        updateSchedule(first, firstCsrf, meeting, scheduleWrite("2030-01-01T11:00:00Z", null, 1));
        var optIn = first.writeAsync(meeting + "/reminder", "PUT", firstCsrf, REMINDER_ON);
        var retry = second.writeAsync(meeting + "/reminder", "PUT", secondCsrf, REMINDER_ON);
        var move = first.writeAsync(meeting + "/schedule", "PUT", firstCsrf,
                scheduleWrite("2030-01-01T12:00:00Z", null, 2));
        var subscribe = second.writeAsync(PUSH_SUBSCRIPTIONS, "POST", secondCsrf,
                pushBody("https://push.example.test/reminder-concurrent-subscription"));
        for (var pending : List.of(optIn, retry, move)) {
            assertThat(pending.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        }
        var registered = subscribe.get(10, TimeUnit.SECONDS);
        assertThat(registered.statusCode()).isEqualTo(201);
        var id = UUID.fromString(json.readTree(registered.body()).get("id").asString());
        assertThat(reminderEnabled(first, meeting)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reminder_preferences WHERE meeting_id = ?",
                Long.class, meetingId(meeting))).isEqualTo(1);
        assertThat(reminderJobs(meeting)).filteredOn(job -> job.status().equals("PENDING")).singleElement()
                .satisfies(job -> {
                    assertThat(job.subscriptionId()).isEqualTo(id);
                    assertThat(job.revision()).isEqualTo(3);
                    assertThat(job.dueAt()).isEqualTo(Instant.parse("2030-01-01T11:50:00Z"));
                });
        assertThat(reminderJobs(meeting)).filteredOn(job -> job.revision() != 3)
                .allSatisfy(job -> assertThat(job.status()).isEqualTo("CANCELED"));
    }

    @Test
    void rejectsAnOptInThatWaitsForADeviceWriteUntilTheMeetingStarts() throws Exception {
        var owner = signIn("reminder-start-boundary", "팀장");
        var account = accountId(owner);
        String csrf = csrfToken(owner);
        var startsAt = Instant.parse("2030-01-01T11:00:00Z");
        when(clock.instant()).thenReturn(startsAt.minusSeconds(1));
        String team = createTeamPath(owner, csrf);
        String meeting = createMeetingPath(owner, csrf, team, UNSCHEDULED_MEETING);
        updateSchedule(owner, csrf, meeting, scheduleWrite(startsAt.toString(), null, 1));

        CompletableFuture<HttpResponse<String>> pending;
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM accounts WHERE id = ? FOR NO KEY UPDATE")) {
                lock.setObject(1, account);
                lock.executeQuery().close();
            }
            pending = owner.writeAsync(meeting + "/reminder", "PUT", csrf, REMINDER_ON);
            Instant deadline = Instant.now().plusSeconds(5);
            boolean waiting;
            do {
                waiting = Boolean.TRUE.equals(jdbc.queryForObject("""
                        SELECT EXISTS (
                            SELECT 1 FROM pg_stat_activity WHERE wait_event_type = 'Lock'
                                AND query LIKE 'SELECT id FROM accounts WHERE id = % FOR NO KEY UPDATE'
                        )
                        """, Boolean.class));
                if (!waiting) {
                    Thread.sleep(10);
                }
            } while (!waiting && Instant.now().isBefore(deadline));
            assertThat(waiting).as("preference write waiting on the account lock").isTrue();
            when(clock.instant()).thenReturn(startsAt);
            connection.commit();
        }
        assertError(pending.get(10, TimeUnit.SECONDS), 409, "INVALID_MEETING_STATE");
        assertThat(reminderEnabled(owner, meeting)).isFalse();
        assertThat(reminderJobs(meeting)).isEmpty();
    }

    @Test
    void rollsBackPreferenceScheduleAndDeviceChangesWhenWritingJobsFails() throws Exception {
        var owner = signIn("reminder-rollback", "팀장");
        String csrf = csrfToken(owner);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T10:00:00Z"));
        String team = createTeamPath(owner, csrf);
        String meeting = createMeetingPath(owner, csrf, team, UNSCHEDULED_MEETING);
        updateSchedule(owner, csrf, meeting, scheduleWrite("2030-01-01T11:00:00Z", null, 1));
        var device = registerPush(owner, csrf, pushBody("https://push.example.test/reminder-rollback-device"));

        jdbc.execute("""
                ALTER TABLE reminder_jobs ADD CONSTRAINT test_reject_reminder_job CHECK (meeting_id <> '%s')
                """.formatted(meetingId(meeting)));
        try {
            assertError(owner.write(meeting + "/reminder", "PUT", csrf, REMINDER_ON), 500, "SERVER_ERROR");
            assertThat(reminderEnabled(owner, meeting)).isFalse();
            assertThat(reminderJobs(meeting)).isEmpty();
        } finally {
            jdbc.execute("ALTER TABLE reminder_jobs DROP CONSTRAINT test_reject_reminder_job");
        }
        setReminder(owner, csrf, meeting, true);
        var initial = reminderJob(meeting, device);
        jdbc.execute("""
                ALTER TABLE reminder_jobs ADD CONSTRAINT test_reject_reminder_change
                CHECK (meeting_id <> '%s' OR (status = 'PENDING' AND schedule_revision = 2 AND subscription_id = '%s'))
                """.formatted(meetingId(meeting), device));
        String newDevice = "https://push.example.test/reminder-rollback-second";
        try {
            assertError(owner.write(meeting + "/schedule", "PUT", csrf,
                    scheduleWrite("2030-01-01T12:00:00Z", null, 2)), 500, "SERVER_ERROR");
            assertError(owner.write(meeting + "/reminder", "PUT", csrf, REMINDER_OFF), 500, "SERVER_ERROR");
            assertError(owner.write(PUSH_SUBSCRIPTIONS + "/" + device, "DELETE", csrf, null), 500, "SERVER_ERROR");
            assertError(owner.postLogout(csrf), 500, "SERVER_ERROR");
            assertError(owner.write(PUSH_SUBSCRIPTIONS, "POST", csrf, pushBody(newDevice)), 500, "SERVER_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE endpoint = ?",
                    Long.class, newDevice)).isZero();
            assertThat(pushRevokedAt(device)).isNull();
            assertThat(reminderEnabled(owner, meeting)).isTrue();
            assertThat(scheduleRevision(meetingId(meeting).toString())).isEqualTo(2);
            assertThat(reminderJobs(meeting)).containsExactly(initial);
        } finally {
            jdbc.execute("ALTER TABLE reminder_jobs DROP CONSTRAINT test_reject_reminder_change");
        }
        updateSchedule(owner, csrf, meeting, scheduleWrite("2030-01-01T12:00:00Z", null, 2));
        assertThat(reminderJobs(meeting)).extracting(ReminderJob::status).containsExactly("CANCELED", "PENDING");
    }

    private void setReminder(Browser browser, String csrf, String meeting, boolean enabled) throws Exception {
        var response = browser.write(meeting + "/reminder", "PUT", csrf, enabled ? REMINDER_ON : REMINDER_OFF);
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        assertThat(json.readTree(response.body())).isEqualTo(json.createObjectNode().put("enabled", enabled));
    }

    private boolean reminderEnabled(Browser browser, String meeting) throws Exception {
        var response = browser.get(meeting);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("reminderEnabled").asBoolean();
    }

    private UUID meetingId(String path) {
        return UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
    }

    private List<ReminderJob> reminderJobs(String meeting) {
        return jdbc.query("""
                SELECT id, subscription_id, schedule_revision, status, due_at, ready_at
                FROM reminder_jobs WHERE meeting_id = ? ORDER BY schedule_revision, subscription_id
                """, (row, index) -> new ReminderJob(row.getObject("id", UUID.class),
                row.getObject("subscription_id", UUID.class), row.getInt("schedule_revision"), row.getString("status"),
                row.getTimestamp("due_at").toInstant(), row.getTimestamp("ready_at").toInstant()), meetingId(meeting));
    }

    private ReminderJob reminderJob(String meeting, UUID subscription) {
        return reminderJobs(meeting).stream().filter(job -> job.subscriptionId().equals(subscription))
                .findFirst().orElseThrow();
    }

    private record ReminderJob(UUID id, UUID subscriptionId, int revision, String status, Instant dueAt,
            Instant readyAt) {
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
        // Align the stored instant with the application clock even if Docker is ahead of the JVM.
        Instant boundary = jdbc.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp.class).toInstant();
        jdbc.update("UPDATE invitations SET expires_at = ? WHERE id = ?", java.sql.Timestamp.from(boundary), invitation);
        when(clock.instant()).thenReturn(boundary.minusSeconds(2));
        assertThat(json.readTree(leader.get(path).body()).get("activeInvitationId").asString())
                .isEqualTo(invitation.toString());
        when(clock.instant()).thenReturn(boundary);
        assertThat(json.readTree(leader.get(path).body()).get("activeInvitationId").isNull()).isTrue();
        when(clock.instant()).thenReturn(boundary.plusSeconds(2));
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

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void acceptsAnInvitationOnceAndReactivatesTheSameMembershipWithANewLink(CapturedOutput output) throws Exception {
        var leader = signIn("invite-leader", "초대 팀장");
        var member = signIn("invite-member", "초대 멤버");
        var outsider = signIn("invite-outsider", "초대 외부 계정");
        UUID memberId = accountId(member);
        String memberCsrf = csrfToken(member);
        String leaderCsrf = csrfToken(leader);
        String outsiderCsrf = csrfToken(outsider);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String invitePath = teamPath + "/invitations";

        // Capture the same request and response summaries that Spring MVC writes at DEBUG.
        var logger = (Logger) LoggerFactory.getLogger("org.springframework.web.servlet.mvc.method.annotation");
        var previousLevel = logger.getLevel();
        InvitationLink first;
        HttpResponse<String> accepted;
        try {
            logger.setLevel(Level.DEBUG);
            first = issue(leader, invitePath, leaderCsrf);
            accepted = member.acceptInvitation(first.token(), memberCsrf);
        } finally {
            logger.setLevel(previousLevel);
        }

        assertThat(first.url().getScheme()).isEqualTo("http");
        assertThat(first.url().getHost()).isEqualTo("localhost");
        assertThat(first.url().getPort()).isEqualTo(5174);
        assertThat(first.url().getPath()).isEqualTo("/invite");
        assertThat(first.url().getRawQuery()).isNull();
        assertThat(Base64.getUrlDecoder().decode(first.token())).hasSize(32);
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(first.token().getBytes(StandardCharsets.UTF_8));
        assertThat(jdbc.queryForObject("SELECT token_digest FROM invitations WHERE id = ?", byte[].class, first.id()))
                .isEqualTo(hash);
        assertThat(output.getAll().contains("Writing [InviteLink[")).isTrue();
        assertThat(output.getAll().contains("InvitationRequest@")).isTrue();
        assertThat(output.getAll().contains(first.token())).as("invitation token absent from logs").isFalse();

        assertThat(accepted.statusCode()).isEqualTo(200);
        assertPrivateNoStore(accepted);
        var joinedTeam = json.readTree(accepted.body());
        assertThat(joinedTeam.get("role").asString()).isEqualTo("MEMBER");
        assertThat(teamPath).isEqualTo("/api/teams/" + joinedTeam.get("id").asString());
        UUID membership = jdbc.queryForObject("SELECT id FROM memberships WHERE account_id = ?", UUID.class, memberId);
        var repeated = member.acceptInvitation(first.token(), memberCsrf);
        assertThat(repeated.statusCode()).isEqualTo(200);
        assertThat(json.readTree(repeated.body())).isEqualTo(joinedTeam);
        assertThat(json.readTree(member.get(teamPath).body()).get("team")).isEqualTo(joinedTeam);
        assertThat(json.readTree(leader.get(teamPath).body()).get("members")).hasSize(2);
        assertError(outsider.acceptInvitation(first.token(), outsiderCsrf), 409, "INVITE_USED");
        assertError(leader.write(invitePath + "/" + first.id(), "DELETE", leaderCsrf, null), 409, "INVITE_USED");
        assertError(member.write(invitePath, "POST", memberCsrf, null), 403, "FORBIDDEN");
        assertError(outsider.write(invitePath, "POST", outsiderCsrf, null), 404, "NOT_FOUND");

        InvitationLink unused = issue(leader, invitePath, leaderCsrf);
        assertError(member.write(invitePath + "/" + unused.id(), "DELETE", memberCsrf, null), 403, "FORBIDDEN");
        assertError(outsider.write(invitePath + "/" + unused.id(), "DELETE", outsiderCsrf, null), 404, "NOT_FOUND");
        assertThat(member.acceptInvitation(unused.token(), memberCsrf).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT accepted_at IS NULL FROM invitations WHERE id = ?",
                Boolean.class, unused.id())).isTrue();

        jdbc.update("UPDATE memberships SET revoked_at = CURRENT_TIMESTAMP WHERE id = ?", membership);
        assertError(member.acceptInvitation(first.token(), memberCsrf), 409, "INVITE_USED");
        assertThat(member.acceptInvitation(unused.token(), memberCsrf).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForList("SELECT id FROM memberships WHERE account_id = ? AND revoked_at IS NULL",
                UUID.class, memberId)).containsExactly(membership);
        assertThat(jdbc.queryForObject("SELECT accepted_by FROM invitations WHERE id = ?", UUID.class, unused.id()))
                .isEqualTo(memberId);
    }

    @Test
    void b10B17B23UseServerTimeAtTheExactExpiry(
            @Autowired com.oneul.shareroom.account.application.DataRequests exports) throws Exception {
        var leader = signIn("edge-time-owner", "시각 검증");
        var member = signIn("edge-time-member", "시간 검증");
        UUID owner = accountId(leader);
        String csrf = csrfToken(leader), memberCsrf = csrfToken(member);
        var midnight = Instant.parse("2028-02-28T15:00:00Z");
        String team = createTeamPath(leader, csrf);
        for (long us : new long[]{-1, 0, 1}) {
            when(clock.instant()).thenReturn(midnight);
            String target = createTeamPath(leader, csrf);
            var link = issue(leader, target + "/invitations", csrf);
            assertThat(link.expiresAt()).isEqualTo(midnight.plus(Duration.ofDays(1)));
            when(clock.instant()).thenReturn(link.expiresAt().plusNanos(us*1000));
            assertThat(member.acceptInvitation(link.token(), memberCsrf).statusCode()).isEqualTo(us < 0 ? 200 : 410);
        }
        when(clock.instant()).thenReturn(midnight);
        var archive = exports.create(owner, UUID.randomUUID(),
                com.oneul.shareroom.account.application.DataRequests.Kind.EXPORT);
        var revoked = exports.create(owner, UUID.randomUUID(),
                com.oneul.shareroom.account.application.DataRequests.Kind.EXPORT);
        exports.revoke(owner, revoked.id());
        for (long us : new long[]{-1, 0, 1}) {
            when(clock.instant()).thenReturn(midnight.plus(Duration.ofHours(24)).plusNanos(us*1000));
            assertThat(exports.get(owner,archive.id()).status().name()).isEqualTo(us < 0 ? "READY" : "EXPIRED");
            assertThat(exports.get(owner,revoked.id()).status().name()).isEqualTo("REVOKED");
        }
        when(clock.instant()).thenReturn(midnight);
        for (Instant delivery : new Instant[]{null,midnight.minusNanos(1000),midnight,midnight.plusNanos(1000)}) {
            var input = new Notices.Compose("공지","테스트",Notices.Audience.TEAM,List.of(),delivery,null);
            if (delivery == null || delivery.isAfter(midnight))
                assertThat(notices.compose(pathId(team),null,owner,UUID.randomUUID(),input)).isNotNull();
            else org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    notices.compose(pathId(team),null,owner,UUID.randomUUID(),input))
                    .isInstanceOf(com.oneul.shareroom.api.ApiFailure.class);
        }
    }

    @Test
    void b14AndB15FriendChatRejectsWhitespaceAndRetainsOnlyValidMessages() throws Exception {
        var sender=signIn("boundary-sender","친구");
        var recipient=signIn("boundary-reader","수신");
        String csrf=csrfToken(sender);
        String friends="/api/friends";
        var request=json.writeValueAsString(Map.of("accountId",accountId(recipient)));
        assertThat(sender.write(friends,"POST",csrf,request).statusCode()).isEqualTo(204);
        var id=json.readTree(recipient.get(friends).body()).path("items").get(0).path("id").asString();
        var connection=friends+"/"+id;
        assertThat(recipient.write(connection+"/accept","POST",csrfToken(recipient),null).statusCode()).isEqualTo(204);
        var chat=connection+"/chat";
        for (int n : new int[]{0,1,1999,2000,2001}) {
            String payload=json.createObjectNode().put("body",n==0 ? "  " : "😀".repeat(n)).toString();
            assertThat(sender.postWithKey(chat,UUID.randomUUID().toString(),csrf,payload).statusCode())
                    .isEqualTo(n==0 || n>2000 ? 400:204);
        }
        String withSpaces=json.createObjectNode().put("body"," "+"가".repeat(1999)+" ").toString();
        assertError(sender.postWithKey(chat,UUID.randomUUID().toString(),csrf,withSpaces),400,"VALIDATION_FAILED");
        assertThat(json.readTree(recipient.get(chat).body()).path("items")).hasSize(3);
        for(int n=4;n<=31;n++) {
            assertThat(sender.postWithKey(chat,UUID.randomUUID().toString(),csrf,"{\"body\":\"대화\"}").statusCode()).isEqualTo(204);
            if(n<29) continue;
            var page=json.readTree(recipient.get(chat).body());
            assertThat(page.path("items").size()).isEqualTo(Math.min(30,n));
            if(n==31) assertThat(json.readTree(recipient.get(chat+"?cursor="+page.path("nextCursor").asString()).body())
                    .path("items")).hasSize(1);
            else assertThat(page.path("nextCursor").isNull()).isTrue();
        }
    }

    @Test
    void b15B18AndB19CheckPagingCooldownAndReactions() throws Exception {
        var author = signIn("edge-chat-owner", "대화 검증");
        var target = signIn("edge-chat-target", "수신 확인");
        String a=csrfToken(author), t=csrfToken(target);
        String team=createTeamPath(author,a), board=team+"/board", chat=team+"/chat";
        assertThat(target.acceptInvitation(issue(author,team+"/invitations",a).token(),t).statusCode()).isEqualTo(200);
        for (int n=1;n<=31;n++) {
            assertThat(author.postWithKey(chat,UUID.randomUUID().toString(),a,"{\"body\":\"메시지"+n+"\"}")
                    .statusCode()).isEqualTo(204);
            if(n<29) continue;
            var page=json.readTree(target.get(chat).body());
            assertThat(page.path("items").size()).isEqualTo(Math.min(30,n));
            if(n==31) {
                var next=json.readTree(target.get(chat+"?cursor="+page.path("nextCursor").asString()).body());
                assertThat(next.path("items").size()).isOne();
                assertThat(next.path("items").get(0).path("body").asString()).isEqualTo("메시지1");
            } else assertThat(page.path("nextCursor").isNull()).isTrue();
        }
        var start=Instant.parse("2028-02-28T15:00:00Z");
        var send="{\"action\":\"cheer\",\"target\":\""+ownMembershipId(target,team)+"\",\"phrase\":\"응원해요\"}";
        when(clock.instant()).thenReturn(start);
        changeBoard(author,board,a,send);
        String id=readBoard(target,board).path("cheers").get(0).path("id").asString();
        when(clock.instant()).thenReturn(start.plusSeconds(3).minusNanos(1000));
        assertError(author.postWithKey(board,UUID.randomUUID().toString(),a,send),409,"VERSION_CONFLICT");
        when(clock.instant()).thenReturn(start.plusSeconds(3));
        changeBoard(author,board,a,send);
        when(clock.instant()).thenReturn(start.plusSeconds(6).plusNanos(1000));
        changeBoard(author,board,a,send);
        var expires=start.plus(Duration.ofDays(30));
        when(clock.instant()).thenReturn(expires.minusNanos(1000));
        changeBoard(target,board,t,reaction(id,true));
        for (var at : new Instant[]{expires,expires.plusNanos(1000)}) {
            when(clock.instant()).thenReturn(at);
            assertError(target.postWithKey(board,UUID.randomUUID().toString(),t,reaction(id,false)),404,"NOT_FOUND");
        }
    }

    @Test
    void expiresAtTwentyFourHoursAndRevokesUnusedLinksOnReplacementOrDeletion() throws Exception {
        var leader = signIn("invite-expiry-leader", "만료 확인 팀장");
        var member = signIn("invite-expiry-member", "만료 확인 멤버");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String invitePath = teamPath + "/invitations";
        Instant issuedAt = Instant.parse("2026-12-01T00:00:00Z");

        when(clock.instant()).thenReturn(issuedAt);
        InvitationLink original = issue(leader, invitePath, leaderCsrf);
        assertThat(original.expiresAt()).isEqualTo(issuedAt.plus(Duration.ofHours(24)));
        when(clock.instant()).thenReturn(original.expiresAt().minusNanos(1_000));
        assertThat(json.readTree(leader.get(teamPath).body()).get("activeInvitationId").asString())
                .isEqualTo(original.id().toString());
        when(clock.instant()).thenReturn(original.expiresAt());
        assertError(member.acceptInvitation(original.token(), memberCsrf), 410, "INVITE_UNAVAILABLE");
        assertThat(json.readTree(leader.get(teamPath).body()).get("activeInvitationId").isNull()).isTrue();

        InvitationLink second = issue(leader, invitePath, leaderCsrf);
        InvitationLink third = issue(leader, invitePath, leaderCsrf);
        assertThat(jdbc.queryForList("""
                SELECT id FROM invitations WHERE id IN (?, ?) AND revoked_at IS NOT NULL
                """, UUID.class, original.id(), second.id()))
                .containsExactlyInAnyOrder(original.id(), second.id());
        assertError(member.acceptInvitation(second.token(), memberCsrf), 410, "INVITE_UNAVAILABLE");
        String revokePath = invitePath + "/" + third.id();
        String otherTeamInvite = createTeamPath(leader, leaderCsrf) + "/invitations/" + third.id();
        assertError(leader.write(otherTeamInvite, "DELETE", leaderCsrf, null), 404, "NOT_FOUND");
        assertThat(leader.write(revokePath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(leader.write(revokePath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertError(member.acceptInvitation(third.token(), memberCsrf), 410, "INVITE_UNAVAILABLE");
        assertError(member.acceptInvitation("a".repeat(43), memberCsrf), 404, "NOT_FOUND");
        assertError(member.acceptInvitation("invalid=token", memberCsrf), 400, "VALIDATION_FAILED");
        assertError(member.acceptInvitation(third.token(), null), 403, "CSRF_INVALID");
        assertError(new Browser().acceptInvitation(third.token(), null), 401, "AUTH_REQUIRED");
    }

    @Test
    void concurrentAcceptsGiveTheInvitationToOneAccount() throws Exception {
        var leader = signIn("invite-race-leader", "동시 수락 팀장");
        var first = signIn("invite-race-first", "첫 수락 계정");
        var second = signIn("invite-race-second", "둘째 수락 계정");
        UUID firstId = accountId(first);
        UUID secondId = accountId(second);
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        String leaderCsrf = csrfToken(leader);
        String path = createTeamPath(leader, leaderCsrf);
        InvitationLink invite = issue(leader, path + "/invitations", leaderCsrf);

        var firstAttempt = first.acceptInvitationAsync(invite.token(), firstCsrf);
        var secondAttempt = second.acceptInvitationAsync(invite.token(), secondCsrf);
        var firstResponse = firstAttempt.join();
        var secondResponse = secondAttempt.join();
        assertThat(new int[]{firstResponse.statusCode(), secondResponse.statusCode()})
                .containsExactlyInAnyOrder(200, 409);
        boolean firstWon = firstResponse.statusCode() == 200;
        assertError(firstWon ? secondResponse : firstResponse, 409, "INVITE_USED");
        UUID winnerId = firstWon ? firstId : secondId;
        assertThat(jdbc.queryForList("SELECT account_id FROM memberships WHERE account_id IN (?, ?)",
                UUID.class, firstId, secondId)).containsExactly(winnerId);
        assertThat(jdbc.queryForObject("SELECT accepted_by FROM invitations WHERE id = ?", UUID.class, invite.id()))
                .isEqualTo(winnerId);
    }

    @Test
    void rollsBackTheMembershipWhenRecordingInvitationUseFails() throws Exception {
        var leader = signIn("invite-rollback-leader", "초대 롤백 팀장");
        var member = signIn("invite-rollback-member", "초대 롤백 멤버");
        UUID actor = accountId(member);
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String path = createTeamPath(leader, leaderCsrf);
        InvitationLink invite = issue(leader, path + "/invitations", leaderCsrf);

        jdbc.execute("ALTER TABLE invitations ADD CONSTRAINT reject_test_accept CHECK (id <> '" + invite.id()
                + "' OR accepted_at IS NULL)");
        try {
            assertError(member.acceptInvitation(invite.token(), memberCsrf), 500, "SERVER_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM memberships WHERE account_id = ?", Long.class, actor))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT accepted_by IS NULL FROM invitations WHERE id = ?",
                    Boolean.class, invite.id())).isTrue();
        } finally {
            jdbc.execute("ALTER TABLE invitations DROP CONSTRAINT reject_test_accept");
        }

        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
    }

    @Test
    void leadersCanRemoveMembersAndMembersCanLeaveTheirOwnTeam() throws Exception {
        var leader = signIn("access-leader", "접근 관리 팀장");
        var member = signIn("access-member", "접근 관리 멤버");
        var outsider = signIn("access-outsider", "접근 관리 외부 계정");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String otherTeamPath = createTeamPath(member, memberCsrf);
        String invitations = teamPath + "/invitations";
        var invite = issue(leader, invitations, leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String leaderMembership = membershipId(leader, teamPath, 0);
        String memberMembership = membershipId(member, teamPath, 1);
        String leaderPath = teamPath + "/members/" + leaderMembership;
        String memberPath = teamPath + "/members/" + memberMembership;
        String otherMembership = membershipId(member, otherTeamPath, 0);

        assertError(outsider.get(teamPath), 404, "NOT_FOUND");
        assertError(outsider.write(invitations, "POST", outsiderCsrf, null), 404, "NOT_FOUND");
        assertError(outsider.write(memberPath, "DELETE", outsiderCsrf, null), 404, "NOT_FOUND");
        assertError(member.write(invitations, "POST", memberCsrf, null), 403, "FORBIDDEN");
        assertError(member.write(leaderPath, "DELETE", memberCsrf, null), 403, "FORBIDDEN");
        assertError(leader.write(teamPath + "/members/" + otherMembership, "DELETE", leaderCsrf, null),
                404, "NOT_FOUND");
        assertError(leader.write(leaderPath, "DELETE", leaderCsrf, null), 409, "LEADER_REQUIRED");

        String label = "{\"positionLabel\":\"자료 조사\"}";
        assertError(member.write(memberPath, "PATCH", memberCsrf, label), 403, "FORBIDDEN");
        assertError(leader.write(teamPath + "/members/" + otherMembership, "PATCH", leaderCsrf, label), 404, "NOT_FOUND");
        assertThat(leader.write(memberPath, "PATCH", leaderCsrf, label).statusCode()).isEqualTo(204);
        assertThat(member.get(teamPath).body()).contains("자료 조사");
        assertThat(leader.write(memberPath, "PATCH", leaderCsrf, "{\"positionLabel\":null}").statusCode()).isEqualTo(204);
        assertThat(member.get(teamPath).body()).doesNotContain("자료 조사");
        var removal = leader.write(memberPath, "DELETE", leaderCsrf, null);
        assertThat(removal.statusCode()).isEqualTo(204);
        assertThat(removal.body()).isEmpty();
        assertPrivateNoStore(removal);
        assertThat(leader.write(memberPath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertError(member.get(teamPath), 404, "NOT_FOUND");
        assertError(member.write(invitations, "POST", memberCsrf, null), 404, "NOT_FOUND");
        assertError(member.write(invitations + "/" + invite.id(), "DELETE", memberCsrf, null), 404, "NOT_FOUND");
        assertError(member.write(memberPath, "DELETE", memberCsrf, null), 404, "NOT_FOUND");
        var items = json.readTree(member.get("/api/teams").body()).get("items");
        assertThat(items).hasSize(1);
        assertThat("/api/teams/" + items.get(0).get("id").asString()).isEqualTo(otherTeamPath);

        var rejoin = issue(leader, invitations, leaderCsrf);
        assertThat(member.acceptInvitation(rejoin.token(), memberCsrf).statusCode()).isEqualTo(200);
        assertThat(membershipId(member, teamPath, 1)).isEqualTo(memberMembership);
        assertThat(member.write(memberPath, "DELETE", memberCsrf, null).statusCode()).isEqualTo(204);
        assertError(member.get(teamPath), 404, "NOT_FOUND");
        assertError(member.write(invitations, "POST", memberCsrf, null), 404, "NOT_FOUND");
        var afterLeaving = json.readTree(member.get("/api/teams").body()).get("items");
        assertThat(afterLeaving).isEqualTo(items);
        var remaining = json.readTree(leader.get(teamPath).body()).get("members");
        assertThat(remaining).hasSize(1);
        assertThat(remaining.get(0).get("membershipId").asString()).isEqualTo(leaderMembership);
    }

    @Test
    void teamAccessFollowsCsrfSessionExpiryAndAccountSwitchInTheSameClient() throws Exception {
        var client = signIn("switch-team-owner", "이전 팀 계정");
        UUID owner = accountId(client);
        String ownerCsrf = csrfToken(client);
        String ownerTeam = createTeamPath(client, ownerCsrf);
        String ownerMembership = ownerTeam + "/members/" + membershipId(client, ownerTeam, 0);

        assertError(client.write(ownerMembership, "DELETE", null, null), 403, "CSRF_INVALID");
        assertError(client.write(ownerMembership, "DELETE", "wrong-token", null), 403, "CSRF_INVALID");
        assertThat(client.postLogout(ownerCsrf).statusCode()).isEqualTo(204);

        signIn(client, "switch-team-next", "다음 팀 계정");
        UUID nextAccount = accountId(client);
        assertThat(nextAccount).isNotEqualTo(owner);
        String nextCsrf = csrfToken(client);
        assertError(client.get(ownerTeam), 404, "NOT_FOUND");
        assertError(client.write(ownerMembership, "DELETE", nextCsrf, null), 404, "NOT_FOUND");
        assertThat(json.readTree(client.get("/api/teams").body()).get("items")).isEmpty();

        String nextTeam = createTeamPath(client, nextCsrf);
        String nextMembership = nextTeam + "/members/" + membershipId(client, nextTeam, 0);
        assertThat(jdbc.update("""
                UPDATE spring_session SET last_access_time = 0, expiry_time = 0 WHERE principal_name = ?
                """, nextAccount.toString())).isEqualTo(1);
        assertError(client.get(nextTeam), 401, "AUTH_REQUIRED");
        assertError(client.get("/api/teams"), 401, "AUTH_REQUIRED");
        assertError(client.write(nextMembership, "DELETE", nextCsrf, null), 401, "AUTH_REQUIRED");
    }

    @Test
    void createsAndReadsMeetingPreparationsOnlyWithinTheActiveTeam() throws Exception {
        var leader = signIn("meeting-leader", "회차 팀장");
        var member = signIn("meeting-member", "회차 멤버");
        var outsider = signIn("meeting-outsider", "다른 팀장");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String path = teamPath + "/meetings";
        String otherPath = createTeamPath(outsider, outsiderCsrf) + "/meetings";
        var invite = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String assignee = membershipId(member, teamPath, 1);

        assertError(new Browser().get(path), 401, "AUTH_REQUIRED");
        assertError(leader.write(path, "POST", null, UNSCHEDULED_MEETING), 403, "CSRF_INVALID");
        assertError(member.write(path, "POST", memberCsrf, UNSCHEDULED_MEETING), 403, "FORBIDDEN");
        assertError(outsider.write(path, "POST", outsiderCsrf, UNSCHEDULED_MEETING), 404, "NOT_FOUND");
        var emptyList = json.readTree(member.get(path).body());
        assertThat(emptyList.get("current").isNull()).isTrue();
        assertThat(emptyList.get("recent")).isEmpty();

        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String payload = """
                {"title":"  트랜잭션 격리 수준  ","startsAt":"2030-01-01T21:00:00+09:00",
                 "callUrl":"https://meet.example/room","preparations":[
                  {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                  {"title":"실습 준비","assigneeMembershipId":"%s","dueKind":"FIXED",
                   "fixedDueAt":"2030-01-01T18:00:00+09:00"}]}
                """.formatted(assignee);
        var created = leader.write(path, "POST", leaderCsrf, payload);
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var meeting = json.readTree(created.body());
        String meetingId = meeting.get("id").asString();
        String detailPath = path + "/" + meetingId;
        assertThat(meeting.get("title").asString()).isEqualTo("트랜잭션 격리 수준");
        assertThat(meeting.get("status").asString()).isEqualTo("SCHEDULED");
        assertThat(meeting.get("startsAt").asString()).isEqualTo("2030-01-01T12:00:00Z");
        assertThat(meeting.get("callUrl").asString()).isEqualTo("https://meet.example/room");
        assertThat(meeting.get("version").asInt()).isEqualTo(1);
        assertThat(json.readTree(member.get(path).body()).get("current")).isEqualTo(meeting);

        var detail = member.get(detailPath);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertPrivateNoStore(detail);
        var detailBody = json.readTree(detail.body());
        assertThat(detailBody.get("meeting")).isEqualTo(meeting);
        assertThat(detailBody.get("materials")).isEmpty();
        var preparations = detailBody.get("preparations");
        assertThat(preparations).hasSize(2);
        assertThat(preparations.get(0).get("title").asString()).isEqualTo("공통 준비");
        assertThat(preparations.get(0).get("assigneeMembershipId").isNull()).isTrue();
        assertThat(preparations.get(0).get("dueAt").asString()).isEqualTo("2030-01-01T12:00:00Z");
        assertThat(preparations.get(1).get("assigneeMembershipId").asString()).isEqualTo(assignee);
        assertThat(preparations.get(1).get("dueAt").asString()).isEqualTo("2030-01-01T09:00:00Z");
        assertThat(preparations.get(1).get("dueAt")).isEqualTo(preparations.get(1).get("fixedDueAt"));

        assertError(outsider.get(path), 404, "NOT_FOUND");
        assertError(outsider.get(detailPath), 404, "NOT_FOUND");
        assertError(outsider.get(otherPath + "/" + meetingId), 404, "NOT_FOUND");
        assertError(leader.get(path + "/1-1-1-1-1"), 400, "VALIDATION_FAILED");
        assertThat(leader.write(teamPath + "/members/" + assignee, "DELETE", leaderCsrf, null).statusCode())
                .isEqualTo(204);
        assertError(member.get(path), 404, "NOT_FOUND");
        assertError(member.get(detailPath), 404, "NOT_FOUND");
        assertError(member.write(path, "POST", memberCsrf, UNSCHEDULED_MEETING), 404, "NOT_FOUND");

        var canceledResponse = leader.write(detailPath + "/cancel", "POST", leaderCsrf, versionWrite(1));
        assertThat(canceledResponse.statusCode()).isEqualTo(200);
        assertPrivateNoStore(canceledResponse);
        var canceled = json.readTree(leader.get(detailPath).body());
        assertThat(canceled.get("meeting")).isEqualTo(json.readTree(canceledResponse.body()));
        assertThat(canceled.get("meeting").get("status").asString()).isEqualTo("CANCELED");
        assertThat(canceled.get("meeting").get("startsAt")).isEqualTo(meeting.get("startsAt"));
        assertThat(canceled.get("preparations").get(0).get("dueAt").isNull()).isTrue();
        assertThat(canceled.get("preparations").get(1).get("dueAt").asString()).isEqualTo("2030-01-01T09:00:00Z");
        var emptyAfterCancel = json.readTree(leader.get(path).body());
        assertThat(emptyAfterCancel.get("current").isNull()).isTrue();
        assertThat(emptyAfterCancel.get("recent")).containsExactly(canceled.get("meeting"));
        assertThat(scheduleRevision(meetingId)).isEqualTo(2);
        assertError(leader.write(detailPath + "/schedule", "PUT", leaderCsrf, scheduleWrite(null, null, 2)),
                409, "INVALID_MEETING_STATE");
        assertError(leader.write(detailPath + "/cancel", "POST", leaderCsrf, versionWrite(2)),
                409, "INVALID_MEETING_STATE");
        var replacement = leader.write(path, "POST", leaderCsrf, UNSCHEDULED_MEETING);
        assertThat(replacement.statusCode()).isEqualTo(201);
        var current = json.readTree(replacement.body());
        assertThat(current.get("status").asString()).isEqualTo("UNSCHEDULED");
        assertThat(current.get("startsAt").isNull()).isTrue();
        assertThat(current.get("id").asString()).isNotEqualTo(meetingId);
        var replacedList = json.readTree(leader.get(path).body());
        assertThat(replacedList.get("current")).isEqualTo(current);
        assertThat(replacedList.get("recent")).containsExactly(canceled.get("meeting"));
    }

    @Test
    void rejectsInvalidPreparationsAndRollsBackWhenPreparationStorageFails() throws Exception {
        var leader = signIn("meeting-validation-leader", "준비 검증 팀장");
        var member = signIn("meeting-validation-member", "준비 검증 멤버");
        String csrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String teamPath = createTeamPath(leader, csrf);
        String path = teamPath + "/meetings";
        String otherTeam = createTeamPath(member, memberCsrf);
        var invite = issue(leader, teamPath + "/invitations", csrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String revoked = membershipId(member, teamPath, 1);
        assertThat(leader.write(teamPath + "/members/" + revoked, "DELETE", csrf, null).statusCode())
                .isEqualTo(204);
        String foreign = membershipId(member, otherTeam, 0);
        String preparation = """
                {"title":"저장 성공 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """;
        String assigned = preparation.replace("\"assigneeMembershipId\":null", "\"assigneeMembershipId\":\"%s\"");
        for (String invalid : List.of(assigned.formatted(foreign), assigned.formatted(revoked),
                assigned.formatted(UUID.randomUUID()), preparation.replace("MEETING_START", "FIXED"),
                preparation.replace("\"fixedDueAt\":null", "\"fixedDueAt\":\"2030-01-01T00:00:00Z\""))) {
            assertError(leader.write(path, "POST", csrf, withPreparations(preparation + "," + invalid)),
                    400, "VALIDATION_FAILED");
        }
        for (String invalid : List.of(
                UNSCHEDULED_MEETING.replace("\"startsAt\":null", "\"startsAt\":\"2000-01-01T00:00:00Z\""),
                UNSCHEDULED_MEETING.replace("\"startsAt\":null", "\"startsAt\":\"2030-01-01T00:00:00\""),
                UNSCHEDULED_MEETING.replace("\"callUrl\":null", "\"callUrl\":\"https://user:pass@meet.example/room\""),
                UNSCHEDULED_MEETING.replace("\"callUrl\":null,", ""))) {
            assertError(leader.write(path, "POST", csrf, invalid), 400, "VALIDATION_FAILED");
        }
        assertThat(json.readTree(leader.get(path).body()).get("current").isNull()).isTrue();

        UUID teamId = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        jdbc.execute("ALTER TABLE preparations ADD CONSTRAINT reject_test_preparation"
                + " CHECK (title <> '저장 실패 준비')");
        try {
            String rejected = preparation.replace("저장 성공 준비", "저장 실패 준비");
            assertError(leader.write(path, "POST", csrf, withPreparations(preparation + "," + rejected)),
                    500, "SERVER_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM meetings WHERE team_id = ?", Long.class, teamId))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM preparations WHERE team_id = ?", Long.class, teamId))
                    .isZero();
        } finally {
            jdbc.execute("ALTER TABLE preparations DROP CONSTRAINT reject_test_preparation");
        }
        assertThat(leader.write(path, "POST", csrf, withPreparations(preparation)).statusCode()).isEqualTo(201);
    }

    @Test
    void concurrentMeetingCreationLeavesOneCurrentMeetingForResponseRecovery() throws Exception {
        var first = signIn("meeting-race-leader", "동시 생성 팀장");
        var second = signIn("meeting-race-leader", "동시 생성 팀장");
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        String teamPath = createTeamPath(first, firstCsrf);
        String path = teamPath + "/meetings";
        var firstAttempt = first.writeAsync(path, "POST", firstCsrf, UNSCHEDULED_MEETING);
        var secondAttempt = second.writeAsync(path, "POST", secondCsrf, UNSCHEDULED_MEETING);
        var firstResponse = firstAttempt.join();
        var secondResponse = secondAttempt.join();
        assertThat(new int[]{firstResponse.statusCode(), secondResponse.statusCode()})
                .containsExactlyInAnyOrder(201, 409);
        var created = firstResponse.statusCode() == 201 ? firstResponse : secondResponse;
        assertError(created == firstResponse ? secondResponse : firstResponse, 409, "ACTIVE_MEETING_EXISTS");

        // Recover through the list before reading the successful response body.
        var recovered = second.get(path);
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(json.readTree(recovered.body()).get("current")).isEqualTo(json.readTree(created.body()));
        UUID teamId = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM meetings WHERE team_id = ?", Long.class, teamId))
                .isEqualTo(1);
    }

    @Test
    void listsOnlyTheTwentyMostRecentlyUpdatedEndedMeetings() throws Exception {
        var leader = signIn("meeting-history-leader", "회차 이력 팀장");
        UUID actor = accountId(leader);
        String csrf = csrfToken(leader);
        String teamPath = createTeamPath(leader, csrf);
        String path = teamPath + "/meetings";
        UUID teamId = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        Instant start = Instant.parse("2025-01-01T00:00:00Z");
        for (int index = 0; index < 20; index++) {
            jdbc.update("""
                    INSERT INTO meetings (id, team_id, title, status, updated_at)
                    VALUES (?, ?, ?, 'CANCELED', ?)
                    """, UUID.randomUUID(), teamId, "이력 " + index, Timestamp.from(start.plusSeconds(index)));
        }
        UUID completed = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO meetings (id, team_id, title, status, completed_at, completed_by, summary, updated_at)
                VALUES (?, ?, '마무리 기록', 'COMPLETED', ?, ?, '정리 내용', ?)
                """, completed, teamId, Timestamp.from(start.plusSeconds(20)), actor,
                Timestamp.from(start.plusSeconds(20)));
        UUID canceled = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO meetings (id, team_id, previous_meeting_id, title, status, updated_at)
                VALUES (?, ?, ?, '취소 기록', 'CANCELED', ?)
                """, canceled, teamId, completed, Timestamp.from(start.plusSeconds(21)));
        var created = leader.write(path, "POST", csrf, UNSCHEDULED_MEETING);
        assertThat(created.statusCode()).isEqualTo(201);
        var response = leader.get(path);
        assertThat(response.statusCode()).isEqualTo(200);
        var list = json.readTree(response.body());
        assertThat(list.get("current")).isEqualTo(json.readTree(created.body()));
        var history = list.get("recent");
        assertThat(history).hasSize(20);
        assertThat(history.get(0).get("id").asString()).isEqualTo(canceled.toString());
        assertThat(history.get(0).get("previousMeetingId").asString()).isEqualTo(completed.toString());
        assertThat(history.get(1).get("id").asString()).isEqualTo(completed.toString());
        assertThat(history.get(1).get("nextMeetingId").asString()).isEqualTo(canceled.toString());
        assertThat(history.get(1).get("summary").asString()).isEqualTo("정리 내용");
        assertThat(history.get(19).get("title").asString()).isEqualTo("이력 2");
    }

    @Test
    void addsPreparationsToAnExistingMeetingAndPreservesCapturedTaskState() throws Exception {
        var leader = signIn("add-prep-leader", "준비 팀장");
        var member = signIn("add-prep-member", "준비 멤버");
        var leaderCsrf = csrfToken(leader);
        var memberCsrf = csrfToken(member);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String team = createTeamPath(leader, leaderCsrf);
        var invite = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String assignee = membershipId(member, team, 1);
        String commonBody = preparationWrite("공통 준비", null, null);
        String first = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        var material = registerMaterial(leader, leaderCsrf, first, TEMPLATE_MATERIAL);
        var finalized = leader.postWithKey(first + "/finalize", UUID.randomUUID().toString(), leaderCsrf,
                finalizationWrite(1, "첫 회차 마무리", List.of(material.get("id").asString()), commonBody));
        assertThat(finalized.statusCode()).isEqualTo(201);
        var second = json.readTree(finalized.body()).get("nextMeeting");
        String meeting = team + "/meetings/" + second.get("id").asString();
        String path = meeting + "/preparations";
        String commonKey = UUID.randomUUID().toString();
        String newCommonBody = preparationWrite("새 공통 준비", null, null);

        var original = json.readTree(member.get(meeting).body()).get("preparations").get(0);
        var originalTask = (ObjectNode) capturePreparation(member, memberCsrf, meeting, original, 201);
        var completed = patchPersonalTask(member, memberCsrf, originalTask,
                json.createObjectNode().put("isCompleted", true).put("memo", "개인 메모"));
        var commonResponse = leader.postWithKey(path, commonKey, leaderCsrf, newCommonBody);
        assertThat(commonResponse.statusCode()).isEqualTo(201);
        assertPrivateNoStore(commonResponse);
        var common = json.readTree(commonResponse.body());
        assertThat(common.get("dueAt").isNull()).isTrue();
        assertThat(common.get("assigneeMembershipId").isNull()).isTrue();
        String fixedDue = "2030-01-02T09:00:00Z";
        var assignedResponse = leader.postWithKey(path, UUID.randomUUID().toString(), leaderCsrf,
                preparationWrite("지정 준비", assignee, fixedDue));
        assertThat(assignedResponse.statusCode()).isEqualTo(201);
        var assigned = json.readTree(assignedResponse.body());
        assertThat(assigned.get("assigneeMembershipId").asString()).isEqualTo(assignee);
        assertThat(assigned.get("dueAt").asString()).isEqualTo(fixedDue);
        var detail = json.readTree(member.get(meeting).body());
        assertThat(detail.get("meeting")).isEqualTo(second);
        assertThat(detail.get("materials")).containsExactly(material);
        assertThat(detail.get("preparations")).containsExactly(original, common, assigned);

        var memberCommon = (ObjectNode) capturePreparation(member, memberCsrf, meeting, common, 201);
        var leaderCommon = capturePreparation(leader, leaderCsrf, meeting, common, 201);
        assertThat(leaderCommon.get("id")).isNotEqualTo(memberCommon.get("id"));
        assertThat(capturePreparation(member, memberCsrf, meeting, common, 200)).isEqualTo(memberCommon);
        assertThat(capturePreparation(leader, leaderCsrf, meeting, common, 200)).isEqualTo(leaderCommon);
        assertError(leader.write(capturePath(meeting, assigned), "POST", leaderCsrf, null), 403, "FORBIDDEN");
        var assignedTask = (ObjectNode) capturePreparation(member, memberCsrf, meeting, assigned, 201);
        assertThat(capturePreparation(member, memberCsrf, meeting, assigned, 200)).isEqualTo(assignedTask);

        var current = second;
        for (String start : List.of("2030-01-01T05:00:00Z", "2030-01-01T06:00:00Z")) {
            current = updateSchedule(leader, leaderCsrf, meeting, scheduleWrite(start, null, current.get("version").asInt()));
            assertThat(current.get("id")).isEqualTo(second.get("id"));
            var replay = leader.postWithKey(path, commonKey, leaderCsrf, newCommonBody);
            assertThat(replay.statusCode()).isEqualTo(200);
            assertPrivateNoStore(replay);
            assertThat(json.readTree(replay.body())).isEqualTo(((ObjectNode) common).deepCopy().put("dueAt", start));
            var changedDetail = json.readTree(member.get(meeting).body());
            assertThat(changedDetail.get("preparations").get(2)).isEqualTo(assigned);
            assertThat(readToday(member).get("tasks")).containsExactlyInAnyOrder(
                    withTaskSource(completed, current, original, start),
                    withTaskSource(memberCommon, current, common, start),
                    withTaskSource(assignedTask, current, assigned, fixedDue));
        }
        assertError(leader.postWithKey(path, commonKey, leaderCsrf, commonBody), 409, "IDEMPOTENCY_KEY_REUSED");
    }

    @Test
    void rejectsPreparationWritesWithoutAccessOrAnOpenMeeting() throws Exception {
        var leader = signIn("reject-prep-leader", "준비 검증 팀장");
        var member = signIn("reject-prep-member", "준비 검증 멤버");
        var outsider = signIn("reject-prep-outsider", "다른 팀장");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String team = createTeamPath(leader, leaderCsrf);
        String foreignTeam = createTeamPath(outsider, outsiderCsrf);
        String foreignMember = membershipId(outsider, foreignTeam, 0);
        var invite = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String assignee = membershipId(member, team, 1);
        String meeting = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        String path = meeting + "/preparations";
        String key = UUID.randomUUID().toString();
        String common = preparationWrite("공통 준비", null, null);

        assertError(new Browser().postWithKey(path, key, null, common), 401, "AUTH_REQUIRED");
        assertError(leader.postWithKey(path, key, "wrong-token", common), 403, "CSRF_INVALID");
        assertError(member.postWithKey(path, key, memberCsrf, common), 403, "FORBIDDEN");
        assertError(outsider.postWithKey(path, key, outsiderCsrf, common), 404, "NOT_FOUND");
        assertError(leader.postWithKey(path, null, leaderCsrf, common), 400, "VALIDATION_FAILED");
        assertError(leader.postWithKey(path, "bad-key", leaderCsrf, common), 400, "VALIDATION_FAILED");
        assertError(leader.postWithKey(path, key, leaderCsrf, preparationWrite("다른 팀 준비", foreignMember, null)),
                400, "VALIDATION_FAILED");
        assertError(leader.postWithKey(path, key, leaderCsrf, common.replace("MEETING_START", "FIXED")),
                400, "VALIDATION_FAILED");
        assertThat(leader.write(team + "/members/" + assignee, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertError(member.postWithKey(path, key, memberCsrf, common), 404, "NOT_FOUND");
        assertError(leader.postWithKey(path, key, leaderCsrf, preparationWrite("제외된 멤버 준비", assignee, null)),
                400, "VALIDATION_FAILED");
        assertThat(leader.write(meeting + "/cancel", "POST", leaderCsrf, versionWrite(1)).statusCode()).isEqualTo(200);
        assertError(leader.postWithKey(path, key, leaderCsrf, common), 409, "INVALID_MEETING_STATE");
        assertThat(json.readTree(leader.get(meeting).body()).get("preparations")).isEmpty();

        String next = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        assertThat(leader.postWithKey(next + "/preparations", key, leaderCsrf, common).statusCode()).isEqualTo(201);
    }

    @Test
    void serializesPreparationRetriesAndRejectsAnAddQueuedBehindFinalization() throws Exception {
        var leader = signIn("race-prep-leader", "동시 요청 팀장");
        String csrf = csrfToken(leader);
        String team = createTeamPath(leader, csrf);
        String meeting = createMeetingPath(leader, csrf, team, UNSCHEDULED_MEETING);
        String path = meeting + "/preparations";
        String key = UUID.randomUUID().toString();
        String common = preparationWrite("공통 준비", null, null);

        var first = leader.postWithKeyAsync(path, key, csrf, common);
        var retry = leader.postWithKeyAsync(path, key, csrf, common);
        var firstResponse = first.get(10, TimeUnit.SECONDS);
        var retryResponse = retry.get(10, TimeUnit.SECONDS);
        assertThat(List.of(firstResponse.statusCode(), retryResponse.statusCode())).containsExactlyInAnyOrder(201, 200);
        var saved = json.readTree(firstResponse.body());
        assertThat(json.readTree(retryResponse.body())).isEqualTo(saved);
        assertThat(json.readTree(leader.get(meeting).body()).get("preparations")).containsExactly(saved);

        CompletableFuture<HttpResponse<String>> finalization;
        CompletableFuture<HttpResponse<String>> pendingAdd;
        UUID teamId = UUID.fromString(team.substring(team.lastIndexOf('/') + 1));
        try (var connection = jdbc.getDataSource().getConnection()) {
            connection.setAutoCommit(false);
            try (var lock = connection.prepareStatement("SELECT id FROM teams WHERE id = ? FOR UPDATE")) {
                lock.setObject(1, teamId);
                lock.executeQuery().close();
            }
            finalization = leader.postWithKeyAsync(meeting + "/finalize", UUID.randomUUID().toString(), csrf,
                    finalizationWrite(1, "마무리", List.of(), ""));
            awaitTeamLockWaiters(1);
            pendingAdd = leader.postWithKeyAsync(path, UUID.randomUUID().toString(), csrf,
                    preparationWrite("마무리 뒤의 준비", null, null));
            awaitTeamLockWaiters(2);
            connection.commit();
        }
        assertThat(finalization.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(201);
        assertError(pendingAdd.get(10, TimeUnit.SECONDS), 409, "INVALID_MEETING_STATE");
        assertThat(json.readTree(leader.get(meeting).body()).get("preparations")).containsExactly(saved);
        var recovered = leader.postWithKey(path, key, csrf, common);
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(json.readTree(recovered.body())).isEqualTo(saved);
    }

    private void awaitTeamLockWaiters(long expected) throws Exception {
        // The lock holder and three waiters may occupy the entire application pool.
        // Reuse exactly one test-only connection per observation and never leave it open.
        var appPool = jdbc.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class);
        assertThat(appPool.getMaximumPoolSize()).isEqualTo(4);
        var observer = java.sql.DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
        long waiting;
        try (observer; var statement = observer.prepareStatement("""
                SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'
                    AND query LIKE 'SELECT id FROM teams WHERE id = % FOR UPDATE'
                """)) {
            statement.setQueryTimeout(3);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            do {
                try (var rows = statement.executeQuery()) {
                    assertThat(rows.next()).isTrue();
                    waiting = rows.getLong(1);
                }
                if (waiting < expected) Thread.sleep(10);
            } while (waiting < expected && System.nanoTime() < deadline);
        }
        assertThat(observer.isClosed()).as("test observer closed").isTrue();
        assertThat(waiting).as("meeting writes waiting on the team lock").isEqualTo(expected);
        System.out.printf("OBSERVER pool=4 observer=1 waiting=%d closed=true%n",waiting);
    }

    private String preparationWrite(String title, String assignee, String fixedDue) {
        return json.createObjectNode().put("title", title).put("assigneeMembershipId", assignee)
                .put("dueKind", fixedDue == null ? "MEETING_START" : "FIXED").put("fixedDueAt", fixedDue).toString();
    }

    private JsonNode capturePreparation(Browser owner, String csrf, String meeting, JsonNode preparation, int status)
            throws Exception {
        var response = owner.write(capturePath(meeting, preparation), "POST", csrf, null);
        assertThat(response.statusCode()).isEqualTo(status);
        return json.readTree(response.body());
    }

    @Test
    void updatesScheduleAndLinksWithoutReplacingTheMeetingOrPreparations() throws Exception {
        var leader = signIn("schedule-leader", "일정 팀장");
        var member = signIn("schedule-member", "일정 멤버");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String teamPath = createTeamPath(leader, leaderCsrf);
        var invite = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);

        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String body = withPreparations("""
                {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"고정 준비","assigneeMembershipId":null,"dueKind":"FIXED",
                 "fixedDueAt":"2030-01-01T09:00:00Z"}
                """);
        String detailPath = createMeetingPath(leader, leaderCsrf, teamPath, body);
        var initialDetails = json.readTree(member.get(detailPath).body());
        String meetingId = initialDetails.get("meeting").get("id").asString();
        var initialPreparations = initialDetails.get("preparations");
        assertThat(scheduleRevision(meetingId)).isEqualTo(1);

        String firstStart = "2030-01-01T12:00:00Z";
        var scheduled = updateSchedule(leader, leaderCsrf, detailPath,
                scheduleWrite("2030-01-01T21:00:00+09:00", null, 1));
        assertThat(scheduled.get("id").asString()).isEqualTo(meetingId);
        assertThat(scheduled.get("status").asString()).isEqualTo("SCHEDULED");
        assertThat(scheduled.get("startsAt").asString()).isEqualTo(firstStart);
        assertThat(scheduled.get("version").asInt()).isEqualTo(2);
        assertThat(scheduleRevision(meetingId)).isEqualTo(2);
        var memberDetail = json.readTree(member.get(detailPath).body());
        assertThat(memberDetail.get("meeting")).isEqualTo(scheduled);
        assertThat(memberDetail.get("preparations").get(0).get("dueAt").asString()).isEqualTo(firstStart);

        // Updating a link can preserve a time that has already passed.
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T13:00:00Z"));
        String callUrl = "https://meet.example/updated";
        var linked = updateSchedule(leader, leaderCsrf, detailPath, scheduleWrite(firstStart, callUrl, 2));
        assertThat(linked.get("startsAt").asString()).isEqualTo(firstStart);
        assertThat(linked.get("callUrl").asString()).isEqualTo(callUrl);
        assertThat(linked.get("version").asInt()).isEqualTo(3);
        assertThat(scheduleRevision(meetingId)).isEqualTo(2);
        assertThat(updateSchedule(leader, leaderCsrf, detailPath, scheduleWrite(firstStart, callUrl, 3)))
                .isEqualTo(linked);
        assertError(leader.write(detailPath + "/schedule", "PUT", leaderCsrf, scheduleWrite(firstStart, callUrl, 2)),
                409, "VERSION_CONFLICT");

        String movedStart = "2030-01-02T12:00:00Z";
        var moved = updateSchedule(leader, leaderCsrf, detailPath, scheduleWrite(movedStart, null, 3));
        assertThat(moved.get("id").asString()).isEqualTo(meetingId);
        assertThat(moved.get("startsAt").asString()).isEqualTo(movedStart);
        assertThat(moved.get("callUrl").isNull()).isTrue();
        assertThat(moved.get("version").asInt()).isEqualTo(4);
        assertThat(scheduleRevision(meetingId)).isEqualTo(3);
        var movedDetail = json.readTree(member.get(detailPath).body());
        assertThat(movedDetail.get("meeting")).isEqualTo(moved);
        assertThat(movedDetail.get("preparations").get(0).get("dueAt").asString()).isEqualTo(movedStart);
        assertThat(movedDetail.get("preparations").get(1)).isEqualTo(initialPreparations.get(1));

        var unscheduled = updateSchedule(leader, leaderCsrf, detailPath, scheduleWrite(null, null, 4));
        assertThat(unscheduled.get("status").asString()).isEqualTo("UNSCHEDULED");
        assertThat(unscheduled.get("startsAt").isNull()).isTrue();
        assertThat(unscheduled.get("version").asInt()).isEqualTo(5);
        assertThat(scheduleRevision(meetingId)).isEqualTo(4);
        var finalDetails = json.readTree(member.get(detailPath).body());
        assertThat(finalDetails.get("meeting")).isEqualTo(unscheduled);
        assertThat(finalDetails.get("preparations")).isEqualTo(initialPreparations);
    }

    @Test
    void concurrentScheduleChangeAndCancellationOnlyApplyOneWrite() throws Exception {
        var first = signIn("schedule-race-leader", "일정 동시 변경 팀장");
        var second = signIn("schedule-race-leader", "일정 동시 변경 팀장");
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        String teamPath = createTeamPath(first, firstCsrf);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String firstStart = "2030-01-01T12:00:00Z";
        String nextStart = "2030-01-02T12:00:00Z";
        String detailPath = createMeetingPath(first, firstCsrf, teamPath,
                UNSCHEDULED_MEETING.replace("\"startsAt\":null", "\"startsAt\":\"" + firstStart + "\""));
        var schedule = first.writeAsync(detailPath + "/schedule", "PUT", firstCsrf, scheduleWrite(nextStart, null, 1));
        var cancel = second.writeAsync(detailPath + "/cancel", "POST", secondCsrf, versionWrite(1));
        var scheduled = schedule.join();
        var canceled = cancel.join();
        assertThat(new int[]{scheduled.statusCode(), canceled.statusCode()}).containsExactlyInAnyOrder(200, 409);
        boolean scheduleWon = scheduled.statusCode() == 200;
        assertError(scheduleWon ? canceled : scheduled, 409, "VERSION_CONFLICT");

        var detail = second.get(detailPath);
        assertThat(detail.statusCode()).isEqualTo(200);
        var latest = json.readTree(detail.body()).get("meeting");
        assertThat(latest).isEqualTo(json.readTree((scheduleWon ? scheduled : canceled).body()));
        assertThat(latest.get("version").asInt()).isEqualTo(2);
        assertThat(latest.get("status").asString()).isEqualTo(scheduleWon ? "SCHEDULED" : "CANCELED");
        assertThat(latest.get("startsAt").asString()).isEqualTo(scheduleWon ? nextStart : firstStart);
        assertThat(scheduleRevision(latest.get("id").asString())).isEqualTo(2);
    }

    @Test
    void rejectsInvalidScheduleWritesAndChecksCurrentTeamAccess() throws Exception {
        var leader = signIn("schedule-check-leader", "일정 검증 팀장");
        var member = signIn("schedule-check-member", "일정 검증 멤버");
        var outsider = signIn("schedule-check-outsider", "일정 검증 외부인");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String detailPath = createMeetingPath(leader, leaderCsrf, teamPath, UNSCHEDULED_MEETING);
        String meetingId = detailPath.substring(detailPath.lastIndexOf('/') + 1);
        var invite = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String membership = membershipId(member, teamPath, 1);
        String foreignPath = createTeamPath(outsider, outsiderCsrf) + "/meetings/" + meetingId;
        String schedule = scheduleWrite(null, null, 1);

        assertError(new Browser().write(detailPath + "/cancel", "POST", null, versionWrite(1)),
                401, "AUTH_REQUIRED");
        assertError(leader.write(detailPath + "/schedule", "PUT", null, schedule), 403, "CSRF_INVALID");
        assertError(member.write(detailPath + "/schedule", "PUT", memberCsrf, schedule), 403, "FORBIDDEN");
        assertError(member.write(detailPath + "/cancel", "POST", memberCsrf, versionWrite(1)), 403, "FORBIDDEN");
        assertError(outsider.write(detailPath + "/schedule", "PUT", outsiderCsrf, schedule), 404, "NOT_FOUND");
        assertError(outsider.write(foreignPath + "/cancel", "POST", outsiderCsrf, versionWrite(1)),
                404, "NOT_FOUND");
        assertThat(leader.write(teamPath + "/members/" + membership, "DELETE", leaderCsrf, null).statusCode())
                .isEqualTo(204);
        assertError(member.write(detailPath + "/schedule", "PUT", memberCsrf, schedule), 404, "NOT_FOUND");
        assertError(member.write(detailPath + "/cancel", "POST", memberCsrf, versionWrite(1)), 404, "NOT_FOUND");
        assertError(member.get(detailPath), 404, "NOT_FOUND");

        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        for (String invalid : List.of(scheduleWrite("2030-01-01T00:00:00Z", null, 1),
                scheduleWrite("2030-01-02T12:00:00", null, 1),
                scheduleWrite(null, "http://meet.example/room", 1),
                scheduleWrite(null, "https://user:pass@meet.example/room", 1),
                "{\"startsAt\":null,\"expectedVersion\":1}")) {
            assertError(leader.write(detailPath + "/schedule", "PUT", leaderCsrf, invalid), 400, "VALIDATION_FAILED");
        }
        for (String invalid : List.of("{}", "{\"expectedVersion\":0}", "{\"expectedVersion\":1.5}",
                "{\"expectedVersion\":2147483648}", "{\"expectedVersion\":\"1\"}",
                "{\"expectedVersion\":1,\"extra\":null}")) {
            assertError(leader.write(detailPath + "/cancel", "POST", leaderCsrf, invalid), 400, "VALIDATION_FAILED");
        }
        assertThat(json.readTree(leader.get(detailPath).body()).get("meeting").get("version").asInt()).isEqualTo(1);
        assertThat(scheduleRevision(meetingId)).isEqualTo(1);

        // Issue #17 will create completed meetings through its own HTTP endpoint.
        assertThat(jdbc.update("""
                UPDATE meetings SET status = 'COMPLETED', summary = '마무리 기록',
                    completed_at = CURRENT_TIMESTAMP, completed_by = ?, version = 2
                WHERE id = ?
                """, accountId(leader), UUID.fromString(meetingId))).isEqualTo(1);
        assertError(leader.write(detailPath + "/schedule", "PUT", leaderCsrf, scheduleWrite(null, null, 2)),
                409, "INVALID_MEETING_STATE");
        assertError(leader.write(detailPath + "/cancel", "POST", leaderCsrf, versionWrite(2)),
                409, "INVALID_MEETING_STATE");
    }

    @Test
    void registersAndRevokesTheSameSourceAcrossMeetingDetails() throws Exception {
        var leader = signIn("material-leader", "자료 팀장");
        var member = signIn("material-member", "자료 등록 멤버");
        var outsider = signIn("material-outsider", "자료 외부인");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String teamPath = createTeamPath(leader, leaderCsrf);
        String otherTeamPath = createTeamPath(outsider, outsiderCsrf);
        var invite = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String memberMembership = membershipId(member, teamPath, 1);
        String meetingPath = createMeetingPath(leader, leaderCsrf, teamPath, UNSCHEDULED_MEETING);
        String registerPath = meetingPath + "/materials";
        String listPath = teamPath + "/materials";
        String key = UUID.randomUUID().toString();

        assertError(new Browser().get(listPath), 401, "AUTH_REQUIRED");
        assertError(member.postWithKey(registerPath, key, null, TEMPLATE_MATERIAL), 403, "CSRF_INVALID");
        assertError(member.postWithKey(registerPath, null, memberCsrf, TEMPLATE_MATERIAL), 400, "VALIDATION_FAILED");
        assertError(member.postWithKey(registerPath, "malformed", memberCsrf, TEMPLATE_MATERIAL),
                400, "VALIDATION_FAILED");
        assertError(outsider.postWithKey(registerPath, key, outsiderCsrf, TEMPLATE_MATERIAL), 404, "NOT_FOUND");
        for (String invalid : List.of(TEMPLATE_MATERIAL.replace("TEMPLATE", "UNKNOWN"),
                TEMPLATE_MATERIAL.replace("https://", "http://"),
                TEMPLATE_MATERIAL.replace("https://example.org", "https://actor:secret@example.org"),
                TEMPLATE_MATERIAL.replace("https://example.org", "https://"),
                TEMPLATE_MATERIAL.replace("지난 발표 양식", "   "))) {
            assertError(member.postWithKey(registerPath, key, memberCsrf, invalid), 400, "VALIDATION_FAILED");
        }

        var created = member.postWithKey(registerPath, key, memberCsrf, TEMPLATE_MATERIAL);
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var material = json.readTree(created.body());
        UUID materialId = UUID.fromString(material.get("id").asString());
        String sourceId = meetingPath.substring(meetingPath.lastIndexOf('/') + 1);
        assertThat(material.get("title").asString()).isEqualTo("지난 발표 양식");
        assertThat(material.get("kind").asString()).isEqualTo("TEMPLATE");
        assertThat(material.get("url").asString()).isEqualTo("https://example.org/study-template?view=original#page");
        assertThat(material.get("sourceMeetingId").asString()).isEqualTo(sourceId);
        assertThat(material.get("sourceMeetingTitle").asString()).isEqualTo("첫 회차");

        var retried = member.postWithKey(registerPath, key, memberCsrf, """
                {"kind":"TEMPLATE","url":"https://example.org/study-template?view=original#page","title":" 지난 발표 양식 "}
                """);
        assertThat(retried.statusCode()).isEqualTo(200);
        assertThat(json.readTree(retried.body())).isEqualTo(material);
        assertError(member.postWithKey(registerPath, key, memberCsrf, TEMPLATE_MATERIAL.replace("TEMPLATE", "DECISION")),
                409, "IDEMPOTENCY_KEY_REUSED");
        var list = member.get(listPath);
        assertThat(list.statusCode()).isEqualTo(200);
        assertPrivateNoStore(list);
        assertThat(json.readTree(list.body()).get("items")).containsExactly(material);
        assertThat(json.readTree(leader.get(meetingPath).body()).get("materials")).containsExactly(material);
        assertError(outsider.get(listPath), 404, "NOT_FOUND");
        assertError(outsider.get(meetingPath), 404, "NOT_FOUND");
        assertError(outsider.postWithKey(otherTeamPath + "/meetings/" + sourceId + "/materials",
                key, outsiderCsrf, TEMPLATE_MATERIAL), 404, "NOT_FOUND");
        assertThat(json.readTree(outsider.get(otherTeamPath + "/materials").body()).get("items")).isEmpty();

        String revokePath = listPath + "/" + materialId;
        assertError(outsider.write(otherTeamPath + "/materials/" + materialId, "DELETE", outsiderCsrf, null),
                404, "NOT_FOUND");
        assertError(member.write(revokePath, "DELETE", memberCsrf, null), 403, "FORBIDDEN");
        assertThat(leader.write(meetingPath + "/cancel", "POST", leaderCsrf, versionWrite(1)).statusCode())
                .isEqualTo(200);
        assertError(member.postWithKey(registerPath, UUID.randomUUID().toString(), memberCsrf, TEMPLATE_MATERIAL),
                409, "INVALID_MEETING_STATE");
        assertError(leader.postWithKey(registerPath, UUID.randomUUID().toString(), leaderCsrf, TEMPLATE_MATERIAL),
                409, "INVALID_MEETING_STATE");
        assertThat(member.postWithKey(registerPath, key, memberCsrf, TEMPLATE_MATERIAL).statusCode()).isEqualTo(200);
        String nextMeeting = createMeetingPath(leader, leaderCsrf, teamPath,
                UNSCHEDULED_MEETING.replace("첫 회차", "다음 회차"));
        assertError(member.postWithKey(nextMeeting + "/materials", key, memberCsrf, TEMPLATE_MATERIAL),
                409, "IDEMPOTENCY_KEY_REUSED");

        // Simulate the reference that the next-meeting finalization endpoint will store.
        UUID nextId = UUID.fromString(nextMeeting.substring(nextMeeting.lastIndexOf('/') + 1));
        assertThat(jdbc.update("""
                INSERT INTO meeting_materials (team_id, meeting_id, material_id, position)
                SELECT team_id, ?, id, 0 FROM materials WHERE id = ?
                """, nextId, materialId)).isEqualTo(1);
        assertThat(json.readTree(member.get(nextMeeting).body()).get("materials")).containsExactly(material);
        assertThat(leader.write(teamPath + "/members/" + memberMembership, "DELETE", leaderCsrf, null).statusCode())
                .isEqualTo(204);
        assertError(member.get(listPath), 404, "NOT_FOUND");
        assertError(member.get(nextMeeting), 404, "NOT_FOUND");
        assertError(member.postWithKey(registerPath, key, memberCsrf, TEMPLATE_MATERIAL), 404, "NOT_FOUND");

        var rejoin = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(rejoin.token(), memberCsrf).statusCode()).isEqualTo(200);
        var revoked = leader.write(revokePath, "DELETE", leaderCsrf, null);
        assertThat(revoked.statusCode()).isEqualTo(204);
        assertThat(revoked.body()).isEmpty();
        assertPrivateNoStore(revoked);
        assertThat(leader.write(revokePath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(member.get(listPath).body()).get("items")).isEmpty();
        assertThat(json.readTree(member.get(meetingPath).body()).get("materials")).isEmpty();
        assertThat(json.readTree(member.get(nextMeeting).body()).get("materials")).isEmpty();
        assertError(member.postWithKey(registerPath, key, memberCsrf, TEMPLATE_MATERIAL), 404, "NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_materials WHERE material_id = ?",
                Long.class, materialId)).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT revoked_at IS NOT NULL FROM materials WHERE id = ?",
                Boolean.class, materialId)).isTrue();
    }

    @Test
    void onlyTheTeamLeaderCanAddNewMaterialsToACompletedMeeting() throws Exception {
        var leader = signIn("completed-material-leader", "마무리 자료 팀장");
        var member = signIn("completed-material-member", "마무리 자료 멤버");
        var outsider = signIn("completed-material-outsider", "마무리 자료 외부인");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String team = createTeamPath(leader, leaderCsrf);
        var invite = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String first = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        String path = first + "/materials";
        String originalKey = UUID.randomUUID().toString();
        var original = member.postWithKey(path, originalKey, memberCsrf, TEMPLATE_MATERIAL);
        assertThat(original.statusCode()).isEqualTo(201);
        var originalMaterial = json.readTree(original.body());
        var finalized = leader.postWithKey(first + "/finalize", UUID.randomUUID().toString(), leaderCsrf,
                finalizationWrite(1, "첫 회차 마무리", List.of(originalMaterial.get("id").asString()), ""));
        assertThat(finalized.statusCode()).isEqualTo(201);
        var finalization = json.readTree(finalized.body());
        var firstMeeting = finalization.get("meeting");
        String next = team + "/meetings/" + finalization.get("nextMeeting").get("id").asString();

        String additional = TEMPLATE_MATERIAL.replace("지난 발표 양식", "회차가 끝난 뒤 등록한 원문");
        String key = UUID.randomUUID().toString();
        assertError(new Browser().postWithKey(path, key, null, additional), 401, "AUTH_REQUIRED");
        assertError(leader.postWithKey(path, key, null, additional), 403, "CSRF_INVALID");
        assertError(outsider.postWithKey(path, key, outsiderCsrf, additional), 404, "NOT_FOUND");
        assertError(member.postWithKey(path, key, memberCsrf, additional), 403, "FORBIDDEN");
        var priorReplay = member.postWithKey(path, originalKey, memberCsrf, TEMPLATE_MATERIAL);
        assertThat(priorReplay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(priorReplay.body())).isEqualTo(originalMaterial);
        assertThat(json.readTree(member.get(first).body()).get("materials")).containsExactly(originalMaterial);

        var created = leader.postWithKey(path, key, leaderCsrf, additional);
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var added = json.readTree(created.body());
        assertThat(added.get("sourceMeetingId")).isEqualTo(firstMeeting.get("id"));
        assertThat(added.get("url")).isEqualTo(originalMaterial.get("url"));
        var replay = leader.postWithKey(path, key, leaderCsrf, additional);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body())).isEqualTo(added);
        var completed = json.readTree(member.get(first).body());
        assertThat(completed.get("meeting")).isEqualTo(firstMeeting);
        assertThat(completed.get("materials")).containsExactly(originalMaterial, added);
        assertThat(json.readTree(member.get(next).body()).get("materials")).containsExactly(originalMaterial);
        assertThat(json.readTree(member.get(team + "/materials").body()).get("items"))
                .containsExactlyInAnyOrder(originalMaterial, added);
    }

    @Test
    void rollsBackMaterialClaimsOnLinkFailureAndOnlyRegistersOnceOnConcurrentRetry() throws Exception {
        var first = signIn("material-race", "자료 재시도 팀장");
        var second = signIn("material-race", "자료 재시도 팀장");
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        String teamPath = createTeamPath(first, firstCsrf);
        String meetingPath = createMeetingPath(first, firstCsrf, teamPath, UNSCHEDULED_MEETING);
        String registerPath = meetingPath + "/materials";
        UUID meetingId = UUID.fromString(meetingPath.substring(meetingPath.lastIndexOf('/') + 1));
        String key = UUID.randomUUID().toString();
        jdbc.execute("ALTER TABLE meeting_materials ADD CONSTRAINT reject_test_material_link "
                + "CHECK (meeting_id <> '" + meetingId + "')");
        try {
            assertError(first.postWithKey(registerPath, key, firstCsrf, TEMPLATE_MATERIAL), 500, "SERVER_ERROR");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM materials WHERE source_meeting_id = ?",
                    Long.class, meetingId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_materials WHERE meeting_id = ?",
                    Long.class, meetingId)).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE request_key = ?",
                    Long.class, UUID.fromString(key))).isZero();
        } finally {
            jdbc.execute("ALTER TABLE meeting_materials DROP CONSTRAINT reject_test_material_link");
        }

        var firstAttempt = first.postWithKeyAsync(registerPath, key, firstCsrf, TEMPLATE_MATERIAL);
        var secondAttempt = second.postWithKeyAsync(registerPath, key, secondCsrf, TEMPLATE_MATERIAL);
        var firstResponse = firstAttempt.join();
        var secondResponse = secondAttempt.join();
        assertThat(new int[]{firstResponse.statusCode(), secondResponse.statusCode()}).containsExactlyInAnyOrder(201, 200);
        var material = json.readTree(firstResponse.body());
        assertThat(json.readTree(secondResponse.body())).isEqualTo(material);
        assertThat(json.readTree(second.get(meetingPath).body()).get("materials")).containsExactly(material);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM materials WHERE source_meeting_id = ?",
                Long.class, meetingId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_materials WHERE meeting_id = ?",
                Long.class, meetingId)).isEqualTo(1);
    }

    @Test
    void teamMaterialsReturnAtMostFiftyPublicLinksInReverseRegistrationOrder() throws Exception {
        var leader = signIn("material-history-leader", "자료 이력 팀장");
        UUID actor = accountId(leader);
        String csrf = csrfToken(leader);
        String teamPath = createTeamPath(leader, csrf);
        String meetingPath = createMeetingPath(leader, csrf, teamPath, UNSCHEDULED_MEETING);
        UUID team = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        UUID source = UUID.fromString(meetingPath.substring(meetingPath.lastIndexOf('/') + 1));
        assertThat(jdbc.update("""
                INSERT INTO materials (id, team_id, source_meeting_id, kind, title, url, created_by, created_at, revoked_at)
                SELECT gen_random_uuid(), ?, ?, 'REFERENCE', '자료 ' || n, 'https://example.org/' || n, ?,
                    TIMESTAMPTZ '2030-01-01 00:00:00Z' + n * INTERVAL '1 second',
                    CASE WHEN n = 52 THEN TIMESTAMPTZ '2030-01-02 00:00:00Z' END
                FROM generate_series(1, 52) AS series(n)
                """, team, source, actor)).isEqualTo(52);
        var response = leader.get(teamPath + "/materials");
        assertThat(response.statusCode()).isEqualTo(200);
        var items = json.readTree(response.body()).get("items");
        assertThat(items).hasSize(50);
        assertThat(items.get(0).get("title").asString()).isEqualTo("자료 51");
        assertThat(items.get(49).get("title").asString()).isEqualTo("자료 2");
    }

    @Test
    void finalizesAndRecoversBothMeetingsWithoutDuplicatingSelectedMaterials() throws Exception {
        var leader = signIn("finalize-leader", "마무리 팀장");
        var member = signIn("finalize-reader", "마무리 확인 멤버");
        UUID actor = accountId(leader);
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String teamPath = createTeamPath(leader, leaderCsrf);
        var invite = issue(leader, teamPath + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String assignee = membershipId(member, teamPath, 1);
        String meetingPath = createMeetingPath(leader, leaderCsrf, teamPath, withPreparations("""
                {"title":"이번 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var selected = registerMaterial(member, memberCsrf, meetingPath, TEMPLATE_MATERIAL);
        registerMaterial(member, memberCsrf, meetingPath,
                TEMPLATE_MATERIAL.replace("지난 발표 양식", "선택하지 않은 자료"));
        var before = json.readTree(member.get(meetingPath).body());
        String meetingId = before.get("meeting").get("id").asString();

        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T12:00:00Z"));
        String finalizePath = meetingPath + "/finalize";
        String key = UUID.randomUUID().toString();
        String body = finalizationWrite(1, "  지금까지의 결정  ", List.of(selected.get("id").asString()), """
                {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"실습 준비","assigneeMembershipId":"%s","dueKind":"FIXED",
                 "fixedDueAt":"2030-01-02T09:00:00+09:00"}
                """.formatted(assignee));
        var discarded = leader.postWithKeyDiscardingBody(finalizePath, key, leaderCsrf, body);
        assertThat(discarded.statusCode()).isEqualTo(201);
        assertPrivateNoStore(discarded);

        var replay = leader.postWithKey(finalizePath, key, leaderCsrf, body.replace("  지금까지의 결정  ", "지금까지의 결정"));
        assertThat(replay.statusCode()).isEqualTo(200);
        assertPrivateNoStore(replay);
        var finalized = json.readTree(replay.body());
        var completed = finalized.get("meeting");
        var next = finalized.get("nextMeeting");
        String nextId = next.get("id").asString();
        String nextPath = teamPath + "/meetings/" + nextId;
        assertThat(completed.get("id").asString()).isEqualTo(meetingId);
        assertThat(completed.get("status").asString()).isEqualTo("COMPLETED");
        assertThat(completed.get("summary").asString()).isEqualTo("지금까지의 결정");
        assertThat(completed.get("completedAt").asString()).isEqualTo("2030-01-01T12:00:00Z");
        assertThat(completed.get("version").asInt()).isEqualTo(2);
        assertThat(completed.get("nextMeetingId").asString()).isEqualTo(nextId);
        assertThat(next.get("previousMeetingId").asString()).isEqualTo(meetingId);
        assertThat(next.get("status").asString()).isEqualTo("UNSCHEDULED");
        assertThat(next.get("startsAt").isNull()).isTrue();
        assertThat(next.get("version").asInt()).isEqualTo(1);
        assertThat(scheduleRevision(meetingId)).isEqualTo(2);
        assertThat(scheduleRevision(nextId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT completed_by FROM meetings WHERE id = ?", UUID.class,
                UUID.fromString(meetingId))).isEqualTo(actor);

        var list = json.readTree(member.get(teamPath + "/meetings").body());
        assertThat(list.get("current")).isEqualTo(next);
        assertThat(list.get("recent")).containsExactly(completed);
        var oldDetail = json.readTree(member.get(meetingPath).body());
        assertThat(oldDetail.get("preparations")).isEqualTo(before.get("preparations"));
        var nextDetail = json.readTree(member.get(nextPath).body());
        assertThat(nextDetail.get("materials")).containsExactly(selected);
        assertThat(nextDetail.get("materials").get(0).get("sourceMeetingId").asString()).isEqualTo(meetingId);
        var nextPreparations = nextDetail.get("preparations");
        assertThat(nextPreparations).hasSize(2);
        assertThat(nextPreparations.get(0).get("assigneeMembershipId").isNull()).isTrue();
        assertThat(nextPreparations.get(0).get("dueAt").isNull()).isTrue();
        assertThat(nextPreparations.get(1).get("assigneeMembershipId").asString()).isEqualTo(assignee);
        assertThat(nextPreparations.get(1).get("dueAt").asString()).isEqualTo("2030-01-02T00:00:00Z");

        assertError(leader.postWithKey(finalizePath, key, leaderCsrf, body.replace("지금까지의 결정", "바뀐 요약")),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertError(leader.postWithKey(finalizePath, UUID.randomUUID().toString(), leaderCsrf, body),
                409, "VERSION_CONFLICT");
        var rescheduled = updateSchedule(leader, leaderCsrf, nextPath, scheduleWrite("2030-01-03T12:00:00Z", null, 1));
        var latest = leader.postWithKey(finalizePath, key, leaderCsrf, body);
        assertThat(latest.statusCode()).isEqualTo(200);
        assertThat(json.readTree(latest.body()).get("nextMeeting")).isEqualTo(rescheduled);

        String materialPath = teamPath + "/materials/" + selected.get("id").asString();
        assertThat(leader.write(materialPath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(member.get(nextPath).body()).get("materials")).isEmpty();
        assertThat(json.readTree(member.get(meetingPath).body()).get("materials")).doesNotContain(selected);
        assertThat(leader.postWithKey(finalizePath, key, leaderCsrf, body).statusCode()).isEqualTo(200);

        jdbc.update("UPDATE memberships SET revoked_at = CURRENT_TIMESTAMP WHERE team_id = ? AND account_id = ?",
                UUID.fromString(completed.get("teamId").asString()), actor);
        assertError(leader.postWithKey(finalizePath, key, leaderCsrf, body), 404, "NOT_FOUND");
    }

    @Test
    void rejectsStaleVersionsAndUnavailableMaterialsOrAssigneesBeforeFinalizing() throws Exception {
        var leader = signIn("finalize-check-leader", "마무리 검증 팀장");
        var member = signIn("finalize-check-member", "마무리 검증 멤버");
        var outsider = signIn("finalize-check-other", "다른 팀장");
        String leaderCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String outsiderCsrf = csrfToken(outsider);
        String team = createTeamPath(leader, leaderCsrf);
        String meeting = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        String path = meeting + "/finalize";
        var invite = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String assignee = membershipId(member, team, 1);
        String outsideTeam = createTeamPath(outsider, outsiderCsrf);
        String outsideMeeting = createMeetingPath(outsider, outsiderCsrf, outsideTeam, UNSCHEDULED_MEETING);
        String outsiderMembership = membershipId(outsider, outsideTeam, 0);
        String foreignMaterial = registerMaterial(outsider, outsiderCsrf, outsideMeeting, TEMPLATE_MATERIAL)
                .get("id").asString();
        String revokedMaterial = registerMaterial(leader, leaderCsrf, meeting, TEMPLATE_MATERIAL).get("id").asString();
        assertThat(leader.write(team + "/materials/" + revokedMaterial, "DELETE", leaderCsrf, null).statusCode())
                .isEqualTo(204);

        String key = UUID.randomUUID().toString();
        String initialWrite = finalizationWrite(1, "요약", List.of(), "");
        assertError(member.postWithKey(path, key, memberCsrf, initialWrite), 403, "FORBIDDEN");
        assertError(outsider.postWithKey(path, key, outsiderCsrf, initialWrite), 404, "NOT_FOUND");
        assertError(outsider.postWithKey(outsideTeam + "/meetings/"
                + meeting.substring(meeting.lastIndexOf('/') + 1) + "/finalize", key, outsiderCsrf, initialWrite),
                404, "NOT_FOUND");
        assertError(leader.postWithKey(path, null, leaderCsrf, initialWrite), 400, "VALIDATION_FAILED");
        assertError(leader.postWithKey(path, key, null, initialWrite), 403, "CSRF_INVALID");
        assertThat(leader.write(team + "/members/" + assignee, "DELETE", leaderCsrf, null).statusCode())
                .isEqualTo(204);
        assertError(member.postWithKey(path, key, memberCsrf, initialWrite), 404, "NOT_FOUND");
        updateSchedule(leader, leaderCsrf, meeting, scheduleWrite(null, "https://meet.example/room", 1));
        var before = json.readTree(leader.get(meeting).body());
        assertError(leader.postWithKey(path, key, leaderCsrf, initialWrite), 409, "VERSION_CONFLICT");
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String pastStart = finalizationWrite(2, "요약", List.of(), "")
                .replace("\"startsAt\":null", "\"startsAt\":\"2030-01-01T00:00:00Z\"");
        assertError(leader.postWithKey(path, key, leaderCsrf, pastStart), 400, "VALIDATION_FAILED");
        for (String unavailable : List.of(foreignMaterial, revokedMaterial)) {
            assertError(leader.postWithKey(path, key, leaderCsrf, finalizationWrite(2, "요약", List.of(unavailable), "")),
                    404, "NOT_FOUND");
        }
        for (String unavailable : List.of(assignee, outsiderMembership)) {
            String preparation = """
                    {"title":"담당 준비","assigneeMembershipId":"%s","dueKind":"MEETING_START","fixedDueAt":null}
                    """.formatted(unavailable);
            assertError(leader.postWithKey(path, key, leaderCsrf, finalizationWrite(2, "요약", List.of(), preparation)),
                    400, "VALIDATION_FAILED");
        }
        assertError(leader.postWithKey(path, key, leaderCsrf,
                finalizationWrite(2, "요약", List.of(revokedMaterial, revokedMaterial), "")), 400, "VALIDATION_FAILED");
        assertThat(json.readTree(leader.get(meeting).body())).isEqualTo(before);
        assertThat(json.readTree(leader.get(team + "/meetings").body()).get("recent")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE request_key = ?",
                Long.class, UUID.fromString(key))).isZero();
    }

    @Test
    void concurrentFinalizationsProduceOnlyOneSuccessorPerMeeting() throws Exception {
        var first = signIn("finalize-race", "동시 마무리 팀장");
        var second = signIn("finalize-race", "동시 마무리 팀장");
        String firstCsrf = csrfToken(first);
        String secondCsrf = csrfToken(second);
        String team = createTeamPath(first, firstCsrf);
        String meeting = createMeetingPath(first, firstCsrf, team, UNSCHEDULED_MEETING);
        String body = finalizationWrite(1, "요약", List.of(), "");
        String key = UUID.randomUUID().toString();
        var firstAttempt = first.postWithKeyAsync(meeting + "/finalize", key, firstCsrf, body);
        var secondAttempt = second.postWithKeyAsync(meeting + "/finalize", key, secondCsrf, body);
        var firstResponse = firstAttempt.join();
        var secondResponse = secondAttempt.join();
        assertThat(new int[]{firstResponse.statusCode(), secondResponse.statusCode()}).containsExactlyInAnyOrder(201, 200);
        var pair = json.readTree(firstResponse.body());
        assertThat(json.readTree(secondResponse.body())).isEqualTo(pair);

        String nextId = pair.get("nextMeeting").get("id").asString();
        String nextPath = team + "/meetings/" + nextId + "/finalize";
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        String scheduledBody = body.replace("\"startsAt\":null", "\"startsAt\":\"2030-01-02T21:00:00+09:00\"")
                .replace("\"callUrl\":null", "\"callUrl\":\"https://meet.example/next\"");
        var firstDifferent = first.postWithKeyAsync(nextPath, UUID.randomUUID().toString(), firstCsrf, scheduledBody);
        var secondDifferent = second.postWithKeyAsync(nextPath, UUID.randomUUID().toString(), secondCsrf, scheduledBody);
        var finishedFirst = firstDifferent.join();
        var finishedSecond = secondDifferent.join();
        assertThat(new int[]{finishedFirst.statusCode(), finishedSecond.statusCode()})
                .containsExactlyInAnyOrder(201, 409);
        assertError(finishedFirst.statusCode() == 409 ? finishedFirst : finishedSecond, 409, "VERSION_CONFLICT");
        var list = json.readTree(second.get(team + "/meetings").body());
        assertThat(list.get("recent")).hasSize(2);
        var scheduled = list.get("current");
        assertThat(scheduled.get("previousMeetingId").asString()).isEqualTo(nextId);
        assertThat(scheduled.get("status").asString()).isEqualTo("SCHEDULED");
        assertThat(scheduled.get("startsAt").asString()).isEqualTo("2030-01-02T12:00:00Z");
        assertThat(scheduled.get("callUrl").asString()).isEqualTo("https://meet.example/next");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM meetings WHERE previous_meeting_id = ?",
                Long.class, UUID.fromString(nextId))).isEqualTo(1);
    }

    @Test
    void rollsBackTheFinalizationAndRequestKeyIfNextPreparationStorageFails() throws Exception {
        var leader = signIn("finalize-rollback", "마무리 롤백 팀장");
        String csrf = csrfToken(leader);
        String team = createTeamPath(leader, csrf);
        String meeting = createMeetingPath(leader, csrf, team, withPreparations("""
                {"title":"기존 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var material = registerMaterial(leader, csrf, meeting, TEMPLATE_MATERIAL);
        UUID materialId = UUID.fromString(material.get("id").asString());
        var before = json.readTree(leader.get(meeting).body());
        UUID teamId = UUID.fromString(before.get("meeting").get("teamId").asString());
        String key = UUID.randomUUID().toString();
        String body = finalizationWrite(1, "마무리 요약", List.of(materialId.toString()), """
                {"title":"첫 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"마무리 실패 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """);
        jdbc.execute("ALTER TABLE preparations ADD CONSTRAINT reject_test_finalize_preparation "
                + "CHECK (title <> '마무리 실패 준비')");
        try {
            assertError(leader.postWithKey(meeting + "/finalize", key, csrf, body), 500, "SERVER_ERROR");
            assertThat(json.readTree(leader.get(meeting).body())).isEqualTo(before);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM meetings WHERE team_id = ?", Long.class, teamId))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM preparations WHERE team_id = ?", Long.class, teamId))
                    .isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_materials WHERE material_id = ?",
                    Long.class, materialId)).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM write_requests WHERE request_key = ?",
                    Long.class, UUID.fromString(key))).isZero();
        } finally {
            jdbc.execute("ALTER TABLE preparations DROP CONSTRAINT reject_test_finalize_preparation");
        }
        var retried = leader.postWithKey(meeting + "/finalize", key, csrf, body);
        assertThat(retried.statusCode()).isEqualTo(201);
        String nextId = json.readTree(retried.body()).get("nextMeeting").get("id").asString();
        var nextDetail = json.readTree(leader.get(team + "/meetings/" + nextId).body());
        assertThat(nextDetail.get("materials")).containsExactly(material);
        assertThat(nextDetail.get("preparations")).hasSize(2);
    }

    @Test
    void todayRollsMeetingsAndCompletedTasksOverAtSeoulMidnight() throws Exception {
        assertError(new Browser().get("/api/today"), 401, "AUTH_REQUIRED");
        var owner = signIn("today-midnight", "자정 검증");
        var csrf = csrfToken(owner);
        var account = accountId(owner);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        var empty = readToday(owner);
        assertThat(empty.get("meetings")).isEmpty();
        assertThat(empty.get("tasks")).isEmpty();

        String before = "2030-01-01T14:59:00Z";
        String midnight = "2030-01-01T15:00:00Z";
        String first = createMeetingPath(owner, csrf, createTeamPath(owner, csrf), withPreparations("""
                {"title":"준비 1","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"준비 2","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        String second = createMeetingPath(owner, csrf, createTeamPath(owner, csrf), withPreparations("""
                {"title":"준비 3","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var firstMeeting = updateSchedule(owner, csrf, first, scheduleWrite(before, null, 1));
        var secondMeeting = updateSchedule(owner, csrf, second, scheduleWrite(midnight, null, 1));
        var oldPreps = json.readTree(owner.get(first).body()).get("preparations");
        var newPrep = json.readTree(owner.get(second).body()).get("preparations").get(0);
        var pending = seedPersonalTask(account, oldPreps.get(0), "계속 준비", null, null);
        var previous = seedPersonalTask(account, oldPreps.get(1), "자정 전 완료", before, null);
        var atMidnight = seedPersonalTask(account, newPrep, "자정 완료", midnight, null);

        when(clock.instant()).thenReturn(Instant.parse(before));
        var yesterday = readToday(owner);
        assertThat(yesterday.get("date").asString()).isEqualTo("2030-01-01");
        assertThat(yesterday.get("meetings")).containsExactly(todayMeeting(firstMeeting));
        assertThat(yesterday.get("tasks")).containsExactlyInAnyOrder(
                withTaskSource(pending, firstMeeting, oldPreps.get(0), before),
                withTaskSource(previous, firstMeeting, oldPreps.get(1), before));

        when(clock.instant()).thenReturn(Instant.parse(midnight));
        var today = readToday(owner);
        assertThat(today.get("date").asString()).isEqualTo("2030-01-02");
        assertThat(today.get("meetings")).containsExactly(todayMeeting(secondMeeting));
        assertThat(today.get("tasks")).containsExactlyInAnyOrder(
                withTaskSource(pending, firstMeeting, oldPreps.get(0), before),
                withTaskSource(atMidnight, secondMeeting, newPrep, midnight));
    }

    @Test
    void todayProjectsCurrentScheduleAndMembershipOntoEachOwnersSavedTasks() throws Exception {
        var leader = signIn("today-access-leader", "준비 팀장");
        var member = signIn("today-access-member", "준비 멤버");
        var leaderCsrf = csrfToken(leader);
        var memberCsrf = csrfToken(member);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        var team = createTeamPath(leader, leaderCsrf);
        String invitations = team + "/invitations";
        var invite = issue(leader, invitations, leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        String membership = team + "/members/" + membershipId(member, team, 1);
        String fixedDue = "2030-01-02T09:00:00Z";
        String path = createMeetingPath(leader, leaderCsrf, team, withPreparations("""
                {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"별도 기한","assigneeMembershipId":null,"dueKind":"FIXED","fixedDueAt":"%s"}
                """.formatted(fixedDue)));
        var detail = json.readTree(member.get(path).body());
        var relative = detail.get("preparations").get(0);
        var fixed = detail.get("preparations").get(1);
        var memberId = accountId(member);
        var relativeTask = seedPersonalTask(memberId, relative, "B가 담은 준비", "2029-12-31T23:00:00Z", "B 개인 메모");
        var fixedTask = seedPersonalTask(memberId, fixed, "B의 고정 준비", null, "B 작업 중");
        var leaderTask = seedPersonalTask(accountId(leader), relative, "A의 준비", null, "A 개인 메모");

        var meeting = detail.get("meeting");
        var initial = readToday(member);
        assertThat(initial.get("meetings")).isEmpty();
        assertThat(initial.get("tasks")).containsExactlyInAnyOrder(
                withTaskSource(relativeTask, meeting, relative, null),
                withTaskSource(fixedTask, meeting, fixed, fixedDue));
        assertThat(readToday(leader).get("tasks")).containsExactly(withTaskSource(leaderTask, meeting, relative, null));

        for (var start : List.of("2030-01-01T05:00:00Z", "2030-01-01T06:00:00Z")) {
            meeting = updateSchedule(leader, leaderCsrf, path, scheduleWrite(start, null, meeting.get("version").asInt()));
            var scheduled = readToday(member);
            assertThat(scheduled.get("meetings")).containsExactly(todayMeeting(meeting));
            assertThat(scheduled.get("tasks")).containsExactlyInAnyOrder(
                    withTaskSource(relativeTask, meeting, relative, start),
                    withTaskSource(fixedTask, meeting, fixed, fixedDue));
        }

        var beforeRevocation = readToday(member);
        for (var actor : List.of(leader, member)) {
            assertThat(actor.write(membership, "DELETE", actor == member ? memberCsrf : leaderCsrf, null).statusCode())
                    .isEqualTo(204);
            var inaccessible = readToday(member);
            assertThat(inaccessible.get("meetings")).isEmpty();
            assertThat(inaccessible.get("tasks")).containsExactlyInAnyOrder(relativeTask, fixedTask);
            var rejoin = issue(leader, invitations, leaderCsrf);
            assertThat(member.acceptInvitation(rejoin.token(), memberCsrf).statusCode()).isEqualTo(200);
            assertThat(readToday(member)).isEqualTo(beforeRevocation);
        }

        var unscheduled = updateSchedule(leader, leaderCsrf, path, scheduleWrite(null, null, meeting.get("version").asInt()));
        assertThat(readToday(member)).isEqualTo(initial);
        meeting = updateSchedule(leader, leaderCsrf, path,
                scheduleWrite("2030-01-01T06:00:00Z", null, unscheduled.get("version").asInt()));
        var cancel = leader.write(path + "/cancel", "POST", leaderCsrf, versionWrite(meeting.get("version").asInt()));
        assertThat(cancel.statusCode()).isEqualTo(200);
        var canceledMeeting = json.readTree(cancel.body());
        var canceled = readToday(member);
        assertThat(canceled.get("meetings")).isEmpty();
        assertThat(canceled.get("tasks")).containsExactlyInAnyOrder(
                withTaskSource(relativeTask, canceledMeeting, relative, null),
                withTaskSource(fixedTask, canceledMeeting, fixed, fixedDue));
    }

    @Test
    void capturesOneTaskPerOwnerAcrossConcurrentSessionsAndLostResponses() throws Exception {
        var leader = signIn("capture-leader", "담기 팀장");
        var secondSession = signIn("capture-leader", "담기 팀장");
        var member = signIn("capture-member", "담기 멤버");
        var csrf = csrfToken(leader);
        var secondCsrf = csrfToken(secondSession);
        var memberCsrf = csrfToken(member);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T15:01:00Z"));
        var team = createTeamPath(leader, csrf);
        var invite = issue(leader, team + "/invitations", csrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        var path = createMeetingPath(leader, csrf, team, withPreparations("""
                {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var meeting = updateSchedule(leader, csrf, path, scheduleWrite("2030-01-03T12:00:00Z", null, 1));
        var prep = json.readTree(leader.get(path).body()).get("preparations").get(0);
        var capture = capturePath(path, prep);

        var first = leader.writeAsync(capture, "POST", csrf, null);
        var second = secondSession.writeAsync(capture, "POST", secondCsrf, null);
        var one = first.join();
        var two = second.join();
        assertThat(List.of(one.statusCode(), two.statusCode())).containsExactlyInAnyOrder(201, 200);
        assertPrivateNoStore(one);
        assertPrivateNoStore(two);
        var task = json.readTree(one.body());
        assertThat(json.readTree(two.body())).isEqualTo(task);
        var expected = json.createObjectNode().put("id", UUID.fromString(task.get("id").asString()).toString())
                .put("title", "공통 준비").put("plannedDate", "2030-01-02").put("capturedDate", "2030-01-02")
                .putNull("completedAt").putNull("memo").put("version", 1);
        assertThat(task).isEqualTo(withTaskSource(expected, meeting, prep, "2030-01-03T12:00:00Z"));
        assertThat(readToday(leader).get("tasks")).containsExactly(task);

        var discarded = member.postWithKeyDiscardingBody(capture, null, memberCsrf, null);
        assertThat(discarded.statusCode()).isEqualTo(201);
        var memberToday = readToday(member).get("tasks");
        assertThat(memberToday).hasSize(1);
        var memberTask = memberToday.get(0);
        assertThat(memberTask.get("id")).isNotEqualTo(task.get("id"));
        assertThat(memberTask.get("plannedDate").asString()).isEqualTo("2030-01-02");
        var prepId = UUID.fromString(prep.get("id").asString());
        jdbc.update("UPDATE preparations SET title = '원본의 새 제목' WHERE id = ?", prepId);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-02T15:01:00Z"));
        var replay = member.write(capture, "POST", memberCsrf, null);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body())).isEqualTo(memberTask);
        assertThat(memberTask.get("title").asString()).isEqualTo("공통 준비");
        assertThat(readToday(leader).get("tasks")).containsExactly(task);
        assertThat(jdbc.queryForList("SELECT owner_id FROM personal_tasks WHERE preparation_id = ?", UUID.class, prepId))
                .containsExactlyInAnyOrder(accountId(leader), accountId(member));
    }

    @Test
    void endedMeetingsReopenOnlyPreviouslyCapturedTasksIncludingOlderCompletions() throws Exception {
        var leader = signIn("capture-ended", "종료 회차 팀장");
        var csrf = csrfToken(leader);
        for (String status : List.of("COMPLETED", "CANCELED")) {
            when(clock.instant()).thenReturn(Instant.parse("2030-01-01T15:00:00Z"));
            var team = createTeamPath(leader, csrf);
            var path = createMeetingPath(leader, csrf, team, withPreparations("""
                    {"title":"먼저 담은 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null},
                    {"title":"남은 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                    """));
            var preps = json.readTree(leader.get(path).body()).get("preparations");
            var capture = capturePath(path, preps.get(0));
            var created = leader.write(capture, "POST", csrf, null);
            assertThat(created.statusCode()).isEqualTo(201);
            var original = (ObjectNode) json.readTree(created.body());
            var completedAt = Instant.parse("2030-01-01T16:00:00Z");
            jdbc.update("UPDATE personal_tasks SET completed_at = ?, memo = '개인 완료 메모', version = 2 WHERE id = ?",
                    Timestamp.from(completedAt), UUID.fromString(original.get("id").asString()));
            when(clock.instant()).thenReturn(Instant.parse("2030-01-02T15:00:00Z"));
            if (status.equals("COMPLETED")) {
                var finalized = leader.postWithKey(path + "/finalize", UUID.randomUUID().toString(), csrf,
                        finalizationWrite(1, "마무리", List.of(), ""));
                assertThat(finalized.statusCode()).isEqualTo(201);
            } else {
                assertThat(leader.write(path + "/cancel", "POST", csrf, versionWrite(1)).statusCode()).isEqualTo(200);
            }
            var ended = json.readTree(leader.get(path).body()).get("meeting");
            assertThat(ended.get("status").asString()).isEqualTo(status);
            assertThat(readToday(leader).get("tasks")).isEmpty();

            var replay = leader.write(capture, "POST", csrf, null);
            assertThat(replay.statusCode()).isEqualTo(200);
            var expected = withTaskSource(original, ended, preps.get(0), null)
                    .put("completedAt", completedAt.toString()).put("memo", "개인 완료 메모").put("version", 2);
            assertThat(json.readTree(replay.body())).isEqualTo(expected);
            var reopened = leader.get("/api/today/tasks/" + original.get("id").asString());
            assertThat(reopened.statusCode()).isEqualTo(200);
            assertPrivateNoStore(reopened);
            assertThat(json.readTree(reopened.body())).isEqualTo(expected);
            assertError(leader.write(capturePath(path, preps.get(1)), "POST", csrf, null),
                    409, "INVALID_MEETING_STATE");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM personal_tasks WHERE preparation_id = ?",
                    Integer.class, UUID.fromString(preps.get(1).get("id").asString()))).isZero();
        }
    }

    @Test
    void capturesOnlyAssignedPreparationsWithinAnActiveMembersExactMeetingPath() throws Exception {
        var leader = signIn("capture-access-leader", "담기 권한 팀장");
        var member = signIn("capture-access-member", "준비 담당자");
        var outsider = signIn("capture-access-outsider", "외부인");
        var csrf = csrfToken(leader);
        var memberCsrf = csrfToken(member);
        var outsiderCsrf = csrfToken(outsider);
        var team = createTeamPath(leader, csrf);
        var invite = issue(leader, team + "/invitations", csrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        var assignee = membershipId(member, team, 1);
        var path = createMeetingPath(leader, csrf, team, withPreparations("""
                {"title":"담당자 준비","assigneeMembershipId":"%s","dueKind":"MEETING_START","fixedDueAt":null},
                {"title":"공통 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """.formatted(assignee)));
        var preps = json.readTree(member.get(path).body()).get("preparations");
        var assigned = capturePath(path, preps.get(0));
        var common = capturePath(path, preps.get(1));
        assertError(new Browser().write(assigned, "POST", null, null), 401, "AUTH_REQUIRED");
        assertError(member.write(assigned, "POST", null, null), 403, "CSRF_INVALID");
        assertError(leader.write(assigned, "POST", csrf, null), 403, "FORBIDDEN");
        assertError(outsider.write(common, "POST", outsiderCsrf, null), 404, "NOT_FOUND");
        var captured = member.write(assigned, "POST", memberCsrf, null);
        assertThat(captured.statusCode()).isEqualTo(201);
        var task = json.readTree(captured.body());
        assertThat(readToday(member).get("tasks")).containsExactly(task);

        var otherTeam = createTeamPath(leader, csrf);
        var otherMeeting = createMeetingPath(leader, csrf, otherTeam, UNSCHEDULED_MEETING);
        assertError(leader.write(common.replace(team, otherTeam), "POST", csrf, null), 404, "NOT_FOUND");
        var wrongMeeting = otherMeeting.replace(otherTeam, team);
        var wrongReplay = member.write(capturePath(wrongMeeting, preps.get(0)), "POST", memberCsrf, null);
        assertError(wrongReplay, 404, "NOT_FOUND");
        assertThat(wrongReplay.body()).doesNotContain(task.get("id").asString(), "담당자 준비");
        assertError(leader.write(capturePath(otherMeeting, preps.get(1)), "POST", csrf, null), 404, "NOT_FOUND");
        assertError(leader.write(common.replace(preps.get(1).get("id").asString(), "invalid"), "POST", csrf, null),
                400, "VALIDATION_FAILED");
        assertThat(leader.write(team + "/members/" + assignee, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        var replay = member.write(assigned, "POST", memberCsrf, null);
        assertError(replay, 404, "NOT_FOUND");
        assertThat(replay.body()).doesNotContain(task.get("id").asString(), "담당자 준비");
        assertError(member.write(common, "POST", memberCsrf, null), 404, "NOT_FOUND");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM personal_tasks WHERE preparation_id IN (?, ?)",
                Integer.class, UUID.fromString(preps.get(0).get("id").asString()),
                UUID.fromString(preps.get(1).get("id").asString()))).isEqualTo(1);
    }

    private static String capturePath(String meetingPath, JsonNode preparation) {
        return meetingPath + "/preparations/" + preparation.get("id").asString() + "/capture";
    }

    @Test
    void patchesPersonalTaskCompletionTransitionsAndOnlyTheSuppliedFields() throws Exception {
        var owner = signIn("patch-fields", "할 일 소유자");
        var csrf = csrfToken(owner);
        var original = captureFixedTask(createTeamPath(owner, csrf), owner, owner);
        var first = Instant.parse("2030-01-01T01:00:00Z");
        var later = first.plusSeconds(3600);
        when(clock.instant()).thenReturn(first);
        var completed = patchPersonalTask(owner, csrf, original,
                json.createObjectNode().put("isCompleted", true).put("memo", "개인 메모"));
        assertThat(completed).isEqualTo(original.deepCopy().put("completedAt", first.toString())
                .put("memo", "개인 메모").put("version", 2));

        when(clock.instant()).thenReturn(later);
        var again = patchPersonalTask(owner, csrf, completed, json.createObjectNode().put("isCompleted", true));
        assertThat(again.get("completedAt").asString()).isEqualTo(first.toString());
        assertThat(again.get("memo").asString()).isEqualTo("개인 메모");
        String limit = "🌱".repeat(1000);
        var edited = patchPersonalTask(owner, csrf, again, json.createObjectNode().put("memo", limit));
        assertThat(edited.get("memo").asString()).isEqualTo(limit);
        assertThat(edited.get("completedAt").asString()).isEqualTo(first.toString());
        var reopened = patchPersonalTask(owner, csrf, edited, json.createObjectNode().put("isCompleted", false));
        assertThat(reopened.get("completedAt").isNull()).isTrue();
        assertThat(reopened.get("memo").asString()).isEqualTo(limit);
        var redone = patchPersonalTask(owner, csrf, reopened, json.createObjectNode().put("isCompleted", true));
        assertThat(redone.get("completedAt").asString()).isEqualTo(later.toString());
        var empty = patchPersonalTask(owner, csrf, redone, json.createObjectNode().put("memo", ""));
        assertThat(empty.get("memo").asString()).isEmpty();
        var cleared = patchPersonalTask(owner, csrf, empty, json.createObjectNode().putNull("memo"));
        assertThat(cleared.get("memo").isNull()).isTrue();
        assertThat(cleared.get("completedAt").asString()).isEqualTo(later.toString());
        assertThat(readToday(owner).get("tasks")).containsExactly(cleared);
    }

    @Test
    void rejectsInvalidPersonalTaskPatchesWithoutSavingPartialChanges() throws Exception {
        var owner = signIn("patch-validation", "입력 검증");
        var csrf = csrfToken(owner);
        var original = captureFixedTask(createTeamPath(owner, csrf), owner, owner);
        String path = "/api/today/tasks/" + original.get("id").asString();
        String valid = "{\"expectedVersion\":1,\"isCompleted\":true}";
        assertError(new Browser().write(path, "PATCH", null, valid), 401, "AUTH_REQUIRED");
        assertError(owner.write(path, "PATCH", null, valid), 403, "CSRF_INVALID");
        assertError(owner.write("/api/today/tasks/invalid", "PATCH", csrf, valid), 400, "VALIDATION_FAILED");
        for (String invalid : List.of("{}", "[]", versionWrite(1), "{\"memo\":\"미저장\"}",
                "{\"expectedVersion\":0,\"memo\":null}", "{\"expectedVersion\":1,\"memo\":17}",
                "{\"expectedVersion\":1,\"isCompleted\":null}", "{\"expectedVersion\":1,\"isCompleted\":\"true\"}",
                "{\"expectedVersion\":1,\"memo\":\"미저장\",\"title\":\"다른 제목\"}",
                json.createObjectNode().put("expectedVersion", 1).put("isCompleted", true)
                        .put("memo", "🌱".repeat(1001)).toString())) {
            assertError(owner.write(path, "PATCH", csrf, invalid), 400, "VALIDATION_FAILED");
        }
        assertThat(readToday(owner).get("tasks")).containsExactly(original);
    }

    @Test
    void acceptsOnlyOneConcurrentPersonalTaskPatchForTheSameVersion() throws Exception {
        var first = signIn("patch-concurrent", "동시 수정자");
        var second = signIn("patch-concurrent", "동시 수정자");
        var firstCsrf = csrfToken(first);
        var secondCsrf = csrfToken(second);
        var original = captureFixedTask(createTeamPath(first, firstCsrf), first, first);
        String path = "/api/today/tasks/" + original.get("id").asString();
        var one = first.writeAsync(path, "PATCH", firstCsrf, "{\"expectedVersion\":1,\"memo\":\"첫째\"}");
        var two = second.writeAsync(path, "PATCH", secondCsrf, "{\"expectedVersion\":1,\"memo\":\"둘째\"}");
        var responseOne = one.join();
        var responseTwo = two.join();
        assertThat(List.of(responseOne.statusCode(), responseTwo.statusCode())).containsExactlyInAnyOrder(200, 409);
        boolean firstWon = responseOne.statusCode() == 200;
        assertError(firstWon ? responseTwo : responseOne, 409, "VERSION_CONFLICT");
        var winner = json.readTree((firstWon ? responseOne : responseTwo).body());
        assertThat(winner).isEqualTo(original.deepCopy().put("memo", firstWon ? "첫째" : "둘째").put("version", 2));
        assertThat(readToday(first).get("tasks")).containsExactly(winner);
        assertThat(readToday(second).get("tasks")).containsExactly(winner);
    }

    @Test
    void restrictsPersonalTaskPatchesToTheOwnerAndHidesSourcesAfterRemoval() throws Exception {
        var leader = signIn("patch-private-leader", "팀장");
        var member = signIn("patch-private-member", "개인 할 일 소유자");
        var leaderCsrf = csrfToken(leader);
        var memberCsrf = csrfToken(member);
        var team = createTeamPath(leader, leaderCsrf);
        var invite = issue(leader, team + "/invitations", leaderCsrf);
        assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        var original = captureFixedTask(team, leader, member);
        assertThat(original.get("dueAt").asString()).isEqualTo("2030-01-03T09:00:00Z");
        assertThat(original.get("source").isObject()).isTrue();
        String path = "/api/today/tasks/" + original.get("id").asString();
        assertError(new Browser().get(path), 401, "AUTH_REQUIRED");
        assertError(leader.get(path), 404, "NOT_FOUND");
        for (int version : List.of(1, 5)) {
            var denied = leader.write(path, "PATCH", leaderCsrf,
                    json.createObjectNode().put("expectedVersion", version).put("memo", "팀장 시도").toString());
            assertError(denied, 404, "NOT_FOUND");
        }
        assertThat(readToday(member).get("tasks")).containsExactly(original);
        assertThat(leader.write(team + "/members/" + membershipId(member, team, 1),
                "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        var now = Instant.parse("2030-01-01T02:00:00Z");
        when(clock.instant()).thenReturn(now);
        var updated = patchPersonalTask(member, memberCsrf, original,
                json.createObjectNode().put("isCompleted", true).put("memo", "내 메모"));
        assertThat(updated).isEqualTo(original.deepCopy().putNull("source").putNull("dueAt")
                .put("completedAt", now.toString()).put("memo", "내 메모").put("version", 2));
        assertThat(readToday(member).get("tasks")).containsExactly(updated);
        assertThat(json.readTree(member.get(path).body())).isEqualTo(updated);
        assertThat(readToday(leader).get("tasks")).isEmpty();
    }

    private ObjectNode captureFixedTask(String team, Browser leader, Browser owner) throws Exception {
        var meeting = createMeetingPath(leader, csrfToken(leader), team, withPreparations("""
                {"title":"개인 준비","assigneeMembershipId":null,"dueKind":"FIXED","fixedDueAt":"2030-01-03T09:00:00Z"}
                """));
        var preparation = json.readTree(owner.get(meeting).body()).get("preparations").get(0);
        var capture = owner.write(capturePath(meeting, preparation), "POST", csrfToken(owner), null);
        assertThat(capture.statusCode()).isEqualTo(201);
        return (ObjectNode) json.readTree(capture.body());
    }

    private ObjectNode patchPersonalTask(Browser owner, String csrf, ObjectNode current, ObjectNode changes)
            throws Exception {
        changes.put("expectedVersion", current.get("version").asInt());
        var response = owner.write("/api/today/tasks/" + current.get("id").asString(), "PATCH", csrf, changes.toString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        return (ObjectNode) json.readTree(response.body());
    }

    @Test
    void plansManualTasksBySeoulDateOrDueDateAndKeepsCompletionOnReschedule() throws Exception {
        var owner = signIn("planner-task-owner", "계획 소유자");
        var other = signIn("planner-task-other", "다른 계정");
        String csrf = csrfToken(owner);
        String otherCsrf = csrfToken(other);
        String tasks = "/api/planner/tasks";
        String day = "/api/planner/days/2030-06-12";
        when(clock.instant()).thenReturn(Instant.parse("2030-06-11T16:00:00Z"));
        ObjectNode both = json.createObjectNode().put("title", "오늘 계획과 오늘 기한").put("plannedDate", "2030-06-12")
                .put("dueAt", "2030-06-11T15:00:00Z").put("memo", "개인 메모");
        String key = UUID.randomUUID().toString();
        assertError(new Browser().postWithKey(tasks, key, null, both.toString()), 401, "AUTH_REQUIRED");
        assertError(owner.postWithKey(tasks, key, null, both.toString()), 403, "CSRF_INVALID");
        assertError(owner.postWithKey(tasks, key, csrf, both.deepCopy().put("plannedDate", "2030-02-30").toString()),
                400, "VALIDATION_FAILED");
        owner.allowAnalytics();
        UUID analyticsOwner = accountId(owner);
        String activityCount = "SELECT count(*) FROM service_active_days WHERE account_id = ? AND activity_day = DATE '2030-06-12'";
        assertThat(jdbc.queryForObject(activityCount, Long.class, analyticsOwner)).isZero();
        var created = owner.postWithKey(tasks, key, csrf, both.toString());
        assertThat(jdbc.queryForObject(activityCount, Long.class, analyticsOwner)).isOne();
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var original = json.readTree(created.body());
        var retry = owner.postWithKey(tasks, key, csrf, both.toString());
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(json.readTree(retry.body())).isEqualTo(original);
        assertError(owner.postWithKey(tasks, key, csrf, both.deepCopy().put("title", "다른 요청").toString()),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(jdbc.queryForObject(activityCount, Long.class, analyticsOwner)).isOne();
        var dueOnly = postPlanner(owner, csrf, tasks, both.deepCopy().put("title", "기한만").putNull("plannedDate"));
        var planOnly = postPlanner(owner, csrf, tasks, both.deepCopy().put("title", "할 날짜만").putNull("dueAt"));
        var unplanned = postPlanner(owner, csrf, tasks, both.deepCopy().put("title", "날짜 미정")
                .putNull("plannedDate").putNull("dueAt"));

        var today = json.readTree(owner.get(day).body());
        assertThat(today.get("tasks")).containsExactlyInAnyOrder(original, dueOnly, planOnly);
        assertThat(today.get("unplannedTasks")).containsExactly(unplanned);
        assertThat(today.get("progress")).isEqualTo(json.createObjectNode().put("total", 3).put("done", 0));
        assertThat(readToday(owner).get("tasks")).containsExactlyInAnyOrder(original, dueOnly, planOnly);
        assertThat(json.readTree(other.get(day).body()).get("tasks")).isEmpty();

        String path = tasks + "/" + original.get("id").asString();
        String complete = both.deepCopy().put("isCompleted", true).put("expectedVersion", 1).toString();
        assertError(other.get(path), 404, "NOT_FOUND");
        assertError(other.write(path, "PUT", otherCsrf, complete), 404, "NOT_FOUND");
        assertError(other.write(path + "?expectedVersion=1", "DELETE", otherCsrf, null), 404, "NOT_FOUND");
        var completed = owner.write(path, "PUT", csrf, complete);
        assertThat(completed.statusCode()).isEqualTo(200);
        var saved = json.readTree(completed.body());
        assertThat(saved.get("completedAt").asString()).isEqualTo("2030-06-11T16:00:00Z");
        assertError(owner.write(path, "PUT", csrf, complete), 409, "VERSION_CONFLICT");
        assertError(owner.write(path + "?expectedVersion=1", "DELETE", csrf, null), 409, "VERSION_CONFLICT");

        String move = both.deepCopy().put("plannedDate", "2030-06-13").put("isCompleted", true)
                .put("expectedVersion", 2).toString();
        var moved = json.readTree(owner.write(path, "PUT", csrf, move).body());
        assertThat(moved.get("completedAt")).isEqualTo(saved.get("completedAt"));
        assertThat(moved.get("dueAt")).isEqualTo(original.get("dueAt"));
        assertThat(json.readTree(owner.get(day).body()).get("tasks")).containsExactlyInAnyOrder(moved, dueOnly, planOnly);
        assertThat(json.readTree(owner.get("/api/planner/days/2030-06-13").body()).get("tasks")).containsExactly(moved);
        var page = json.readTree(owner.get(tasks + "?limit=1").body());
        assertThat(page.get("items")).hasSize(1);
        var remaining = json.readTree(owner.get(tasks + "?cursor=" + page.get("nextCursor").asString()).body());
        assertThat(remaining.get("items")).hasSize(3).doesNotContain(page.get("items").get(0));
        assertThat(json.readTree(owner.get(tasks + "?state=DONE").body()).get("items")).containsExactly(moved);
        assertThat(owner.write(path + "?expectedVersion=3", "DELETE", csrf, null).statusCode()).isEqualTo(204);
        assertError(owner.get(path), 404, "NOT_FOUND");
        assertThat(json.readTree(owner.get(day).body()).get("progress")).isEqualTo(json.createObjectNode().put("total", 2).put("done", 0));
    }

    @Test
    void readsPrivateEventsAlongsideTeamMeetingsAndRejectsStaleOrForeignWrites() throws Exception {
        var owner = signIn("planner-event-owner", "약속 소유자");
        var other = signIn("planner-event-other", "다른 계정");
        String csrf = csrfToken(owner);
        String otherCsrf = csrfToken(other);
        String team = createTeamPath(owner, csrf);
        assertThat(other.acceptInvitation(issue(owner, team + "/invitations", csrf).token(), otherCsrf).statusCode())
                .isEqualTo(200);
        String meeting = createMeetingPath(owner, csrf, team, UNSCHEDULED_MEETING);
        var scheduled = updateSchedule(owner, csrf, meeting, scheduleWrite("2030-06-12T06:00:00Z", null, 1));
        String events = "/api/planner/events";
        String day = "/api/planner/days/2030-06-12";
        var fields = json.createObjectNode().put("title", "오전 약속").put("startsAt", "2030-06-12T09:00:00+09:00")
                .put("endsAt", "2030-06-12T10:00:00+09:00").put("memo", "비공개");
        String key = UUID.randomUUID().toString();
        assertError(owner.postWithKey(events, key, csrf, fields.deepCopy().put("endsAt", "2030-06-12T00:00:00Z").toString()),
                400, "VALIDATION_FAILED");
        assertError(owner.get("/api/planner/days/2030-02-30"), 400, "VALIDATION_FAILED");
        var created = owner.postWithKey(events, key, csrf, fields.toString());
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var event = json.readTree(created.body());
        var duplicate = owner.postWithKey(events, key, csrf, fields.toString());
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(json.readTree(duplicate.body())).isEqualTo(event);
        var late = postPlanner(owner, csrf, events, fields.deepCopy().put("title", "늦은 약속")
                .put("startsAt", "2030-06-12T14:59:00Z").putNull("endsAt"));
        var next = postPlanner(owner, csrf, events, fields.deepCopy().put("title", "자정 약속")
                .put("startsAt", "2030-06-12T15:00:00Z").putNull("endsAt"));

        var ownerDay = json.readTree(owner.get(day).body());
        assertThat(ownerDay.get("events")).containsExactly(event, late);
        assertThat(ownerDay.get("meetings")).containsExactly(todayMeeting(scheduled));
        assertThat(json.readTree(owner.get("/api/planner/days/2030-06-13").body()).get("events")).containsExactly(next);
        var otherDay = json.readTree(other.get(day).body());
        assertThat(otherDay.get("meetings")).containsExactly(todayMeeting(scheduled));
        assertThat(otherDay.get("events")).isEmpty();
        String month = "/api/planner/months/2030-06";
        var ownerMonth = owner.get(month);
        assertPrivateNoStore(ownerMonth);
        assertThat(json.readTree(ownerMonth.body())).isEqualTo(json.readTree("""
                [{"date":"2030-06-12","count":3,"firstTitle":"오전 약속"},
                 {"date":"2030-06-13","count":1,"firstTitle":"자정 약속"}]
                """));
        var memberMonth = json.readTree(other.get(month).body());
        assertThat(memberMonth.size()).isEqualTo(1);
        assertThat(memberMonth.get(0).get("firstTitle")).isEqualTo(scheduled.get("title"));
        var outsider = signIn("planner-month-outsider", "다른 팀");
        assertThat(json.readTree(outsider.get(month).body())).isEmpty();
        var summary = dashboard(owner, accountId(owner), "month/2030-06-01");
        assertThat(summary.at("/days/11/schedules").asInt()).isEqualTo(3);
        assertThat(summary.at("/days/11/firstTitle").asString()).isEqualTo("오전 약속");
        var memberSummary = dashboard(other, accountId(other), "month/2030-06-12");
        assertThat(memberSummary.at("/days/11/schedules").asInt()).isOne();
        assertThat(memberSummary.at("/days/11/firstTitle")).isEqualTo(scheduled.get("title"));
        assertThat(dashboard(outsider, accountId(outsider), "month/2030-06-12")
                .at("/days/11/schedules").asInt()).isZero();
        assertError(owner.get("/api/planner/months/2030-13"), 400, "VALIDATION_FAILED");
        var overnight = postPlanner(owner, csrf, events, fields.deepCopy().put("title", "월말 약속")
                .put("startsAt", "2030-06-30T23:00:00+09:00").put("endsAt", "2030-07-02T00:00:00+09:00"));
        assertThat(json.readTree(owner.get("/api/planner/months/2030-07").body())).isEqualTo(json.readTree("""
                [{"date":"2030-07-01","count":1,"firstTitle":"월말 약속"}]
                """));
        assertThat(json.readTree(owner.get("/api/planner/days/2030-07-01").body()).get("events")).containsExactly(overnight);
        assertThat(json.readTree(owner.get("/api/planner/days/2030-07-02").body()).get("events")).isEmpty();
        String path = events + "/" + event.get("id").asString();
        String update = fields.deepCopy().put("title", "바뀐 약속").put("expectedVersion", 1).toString();
        assertError(other.get(path), 404, "NOT_FOUND");
        assertError(other.write(path, "PUT", otherCsrf, update), 404, "NOT_FOUND");
        assertError(other.write(path + "?expectedVersion=1", "DELETE", otherCsrf, null), 404, "NOT_FOUND");
        assertThat(owner.write(path, "PUT", csrf, update).statusCode()).isEqualTo(200);
        assertError(owner.write(path, "PUT", csrf, update), 409, "VERSION_CONFLICT");
        assertError(owner.write(path + "?expectedVersion=1", "DELETE", csrf, null), 409, "VERSION_CONFLICT");
        assertThat(owner.write(path + "?expectedVersion=2", "DELETE", csrf, null).statusCode()).isEqualTo(204);
        assertError(owner.get(path), 404, "NOT_FOUND");
        assertThat(json.readTree(owner.get(day).body()).get("events")).containsExactly(late);
    }

    @Test
    void midnightDefaultSurvivesConcurrentSessionsAndScheduler(
            @Autowired com.oneul.shareroom.today.application.Routines routines) throws Exception {
        var phone = signIn("midnight-owner", "자정 루틴");
        var desktop = signIn("midnight-owner", "자정 루틴");
        var id = accountId(phone);
        String a = csrfToken(phone), b = csrfToken(desktop);
        Instant midnight = Instant.parse("2028-02-28T15:00:00Z");
        when(clock.instant()).thenReturn(midnight.minusSeconds(2));
        var base = postPlanner(phone, a, "/api/planner/routine-templates", (ObjectNode) json.readTree("""
                {"title":"윤일","items":[{"id":null,"title":"읽기","repeat":"DAILY",
                 "startsLocalTime":"09:00","quantity":null,"remindAtStart":true}]}
                """));
        registerPush(phone, a, pushBody("https://push.example.test/leap-day"));
        String defaults = "/api/planner/routine-default";
        String select = json.createObjectNode().set("templateId", base.get("id")).toString();
        assertThat(phone.write(defaults, "PUT", a, select).statusCode()).isEqualTo(200);
        String route = "/api/planner/days/2028-02-29/routine";
        String use = "{\"templateId\":null}";
        routines.prepareReminderDays();
        assertThat(json.readTree(phone.get(route).body()).path("entries")).isEmpty();
        when(clock.instant()).thenReturn(midnight);
        var first = phone.writeAsync(route, "PUT", a, use);
        var second = desktop.writeAsync(route, "PUT", b, use);
        routines.prepareReminderDays();
        var day = json.readTree(first.get(15, TimeUnit.SECONDS).body());
        assertThat(day.path("entries")).hasSize(1);
        assertThat(json.readTree(second.get(15, TimeUnit.SECONDS).body())).isEqualTo(day);
        String where = " FROM personal_reminder_schedule WHERE owner_id=? AND enabled AND remind_at=?";
        Timestamp due = Timestamp.from(midnight.plusSeconds(9*3600));
        when(clock.instant()).thenReturn(midnight.plusSeconds(2));
        routines.prepareReminderDays();
        assertThat(jdbc.queryForObject("SELECT count(*)"+where, Integer.class, id, due)).isOne();
        String path = route + "-entries/" + day.get("entries").get(0).path("id").asString();
        assertThat(phone.write(path, "PATCH", a, "{\"status\":\"SKIPPED\",\"expectedVersion\":1}").statusCode()).isEqualTo(200);
        when(clock.instant()).thenReturn(midnight.plusSeconds(120));
        routines.prepareReminderDays();
        assertThat(json.readTree(desktop.write(route, "PUT", b, use).body())
                .path("entries").get(0).path("status").asString()).isEqualTo("SKIPPED");
        assertThat(jdbc.queryForObject("SELECT count(*)"+where, Integer.class, id, due)).isZero();
        assertThat(phone.write(defaults, "PUT", a, use).statusCode()).isEqualTo(200);
    }

    @Test
    void routineStartRemindersPrepareWithoutOpeningTheAppAndRespectDailyExceptions(
            @Autowired com.oneul.shareroom.today.application.Routines routines,
            @Autowired com.oneul.shareroom.push.infrastructure.PersonalPushJobs jobs) throws Exception {
        var owner = signIn("routine-reminders", "루틴 알림");
        var other = signIn("not-my-routine", "다른 계정");
        UUID id = accountId(owner);
        String csrf = csrfToken(owner);
        String templates = "/api/planner/routine-templates";
        String defaults = "/api/planner/routine-default";
        String days = "/api/planner/days/";
        when(clock.instant()).thenReturn(Instant.parse("2030-06-14T00:00:00Z"));
        var items = (ObjectNode) json.readTree("""
                {"title":"매일","items":[
                  {"id":null,"title":"영어","repeat":"DAILY","startsLocalTime":"09:30","quantity":null,"remindAtStart":true},
                  {"id":null,"title":"평일 운동","repeat":"WEEKDAYS","startsLocalTime":"11:00","quantity":null,"remindAtStart":true},
                  {"id":null,"title":"지나간 시각","repeat":"DAILY","startsLocalTime":"00:00","quantity":null,"remindAtStart":true},
                  {"id":null,"title":"알림 없음","repeat":"DAILY","startsLocalTime":"14:00","quantity":null}]}
                """);
        var base = postPlanner(owner, csrf, templates, items);
        String useBase = json.createObjectNode().set("templateId", base.get("id")).toString();
        var noTime = items.deepCopy();
        ((ObjectNode) noTime.path("items").get(0)).putNull("startsLocalTime");
        assertError(owner.postWithKey(templates, UUID.randomUUID().toString(), csrf, noTime.toString()), 400, "VALIDATION_FAILED");
        assertThat(owner.write(defaults, "PUT", csrf, useBase).statusCode()).isEqualTo(200);
        String friday = days + "2030-06-14/routine";
        routines.prepareReminderDays();
        assertThat(json.readTree(owner.get(friday).body()).path("entries")).isEmpty();
        var device = registerPush(owner, csrf, pushBody("https://push.example.test/routine-start"));
        routines.prepareReminderDays();
        routines.prepareReminderDays();
        String scheduled = "SELECT remind_at FROM personal_reminder_schedule WHERE owner_id=? AND enabled ORDER BY remind_at";
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id))
                .containsExactly(Timestamp.from(Instant.parse("2030-06-14T00:30:00Z")), Timestamp.from(Instant.parse("2030-06-14T02:00:00Z")));
        var day = json.readTree(owner.get(friday).body());
        var entry = day.get("entries").get(0).get("id").asString();
        when(clock.instant()).thenReturn(Instant.parse("2030-06-14T00:31:00Z"));
        var job = jobs.due().stream().filter(j -> j.subscription().equals(device)).findFirst().orElseThrow();
        var claim = jobs.claim(job);
        assertThat(claim).isNotNull();
        assertThat(owner.write(friday + "-entries/" + entry, "PATCH", csrf, "{\"status\":\"DONE\",\"expectedVersion\":1}")
                .statusCode()).isEqualTo(200);
        assertThat(jobs.authorize(job, claim)).isFalse();
        routines.prepareReminderDays();
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id)).hasSize(1);

        // Saturday starts at 15:00 UTC. A delayed batch must still deliver the midnight item.
        when(clock.instant()).thenReturn(Instant.parse("2030-06-14T15:02:20Z"));
        routines.prepareReminderDays();
        routines.prepareReminderDays();
        assertThat(jobs.due().stream().filter(j -> j.subscription().equals(device))
                .map(j -> j.due().toInstant())).containsExactly(Instant.parse("2030-06-14T15:00:00Z"));
        String saturday = days + "2030-06-15/routine";
        var weekend = json.readTree(owner.get(saturday).body());
        assertThat(weekend.path("entries")).hasSize(3);
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id)).containsExactly(
                Timestamp.from(Instant.parse("2030-06-14T02:00:00Z")), Timestamp.from(Instant.parse("2030-06-14T15:00:00Z")),
                Timestamp.from(Instant.parse("2030-06-15T00:30:00Z")));
        String route = templates + "/" + base.path("id").asString() + "/items/" + base.path("items").get(0).path("id").asString() + "/reminder";
        var nextAlert = json.readTree(owner.get("/api/planner/reminders").body()).path("items").get(0);
        assertThat(nextAlert.path("title").asString()).isEqualTo("영어");
        assertThat(nextAlert.path("remindAt").asString()).isEqualTo("2030-06-15T00:30:00Z");
        assertError(other.get("/api/planner/reminders/" + nextAlert.path("id").asString()), 404, "NOT_FOUND");
        String change = "{\"expectedVersion\":1,\"startsLocalTime\":\"10:15\",\"remindAtStart\":true}";
        assertError(other.write(route, "PUT", csrfToken(other), change), 404, "NOT_FOUND");
        assertThat(owner.write(route, "PUT", csrf, change).statusCode()).isEqualTo(200);
        assertError(owner.write(route, "PUT", csrf, change), 409, "VERSION_CONFLICT");
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id)).last().isEqualTo(Timestamp.from(Instant.parse("2030-06-15T01:15:00Z")));
        String off = "{\"expectedVersion\":2,\"startsLocalTime\":\"10:15\",\"remindAtStart\":false}";
        assertThat(owner.write(route, "PUT", csrf, off).statusCode()).isEqualTo(200);
        routines.prepareReminderDays();
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id)).hasSize(2);

        when(clock.instant()).thenReturn(Instant.parse("2030-06-16T01:00:00Z"));
        var alternate = postPlanner(owner, csrf, templates, (ObjectNode) json.readTree("""
                {"title":"주말만","items":[{"id":null,"title":"산책","repeat":"DAILY","startsLocalTime":null,"quantity":null}]}
                """));
        String useAlternate = json.createObjectNode().set("templateId", alternate.get("id")).toString();
        String sunday = days + "2030-06-16/routine";
        assertThat(owner.write(sunday, "PUT", csrf, useAlternate).statusCode()).isEqualTo(200);
        routines.prepareReminderDays();
        assertThat(json.readTree(owner.get(sunday).body()).path("templateId")).isEqualTo(alternate.path("id"));
        when(clock.instant()).thenReturn(Instant.parse("2030-06-17T01:00:00Z"));
        routines.prepareReminderDays();
        assertThat(jdbc.queryForList(scheduled, Timestamp.class, id)).hasSize(3)
                .last().isEqualTo(Timestamp.from(Instant.parse("2030-06-17T02:00:00Z")));
        assertThat(owner.write(defaults, "PUT", csrf, "{\"templateId\":null}").statusCode()).isEqualTo(200);
    }

    @Test
    void readsDayAndTemplatesInOnePrivateRoutineResponse() throws Exception {
        String day = "/api/planner/days/2028-02-29/routine";
        String combined = day + "?includeTemplates=1";
        String templates = "/api/planner/routine-templates";
        assertError(new Browser().get(combined), 401, "AUTH_REQUIRED");
        var owner = signIn("routine-combined", "루틴 소유자");
        var other = signIn("routine-combined-other", "다른 계정");
        String csrf = csrfToken(owner);
        when(clock.instant()).thenReturn(Instant.parse("2028-02-28T15:00:00Z"));
        assertError(owner.get(combined.replace("2028-02-29", "2027-02-29")), 400, "VALIDATION_FAILED");
        for (String value : List.of("", "true", "1&includeTemplates=1")) {
            assertError(owner.get(day + "?includeTemplates=" + value), 400, "VALIDATION_FAILED");
        }

        var example = (ObjectNode) json.readTree("""
                {"title":"기본 양식","items":[
                  {"id":null,"title":"개인 독서","repeat":"DAILY","startsLocalTime":"09:00","quantity":"10쪽"}]}
                """);
        var base = postPlanner(owner, csrf, templates, example);
        postPlanner(owner, csrf, templates, example.deepCopy().put("title", "다른 양식"));
        var selection = json.createObjectNode().set("templateId", base.get("id")).toString();
        assertThat(owner.write("/api/planner/routine-default", "PUT", csrf, selection).statusCode()).isEqualTo(200);

        var unprepared = json.readTree(owner.get(combined).body());
        assertThat(unprepared.path("date").asString()).isEqualTo("2028-02-29");
        assertThat(unprepared.path("templateId").isNull()).isTrue();
        assertThat(unprepared.path("templates")).hasSize(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM routine_days WHERE owner_id = ?",
                Long.class, accountId(owner))).isZero();
        var prepared = owner.write(day, "PUT", csrf, "{\"templateId\":null}");
        assertThat(prepared.statusCode()).isEqualTo(200);
        var response = owner.get(combined);
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        var result = (ObjectNode) json.readTree(response.body());
        assertThat(result.path("templateId")).isEqualTo(base.get("id"));
        assertThat(result.path("entries")).hasSize(1);
        assertThat(result.path("templates").isArray()).isTrue();
        assertThat(result.path("templates")).isEqualTo(json.readTree(owner.get(templates).body()).path("items"));
        result.remove("templates");
        assertThat(result).isEqualTo(json.readTree(owner.get(day).body()));
        assertThat(result).isEqualTo(json.readTree(prepared.body()));

        var hidden = other.get(combined);
        assertThat(hidden.statusCode()).isEqualTo(200);
        assertThat(json.readTree(hidden.body())).isEqualTo(json.readTree("""
                {"date":"2028-02-29","templateId":null,"entries":[],"templates":[]}
                """));
        assertError(other.client.send(HttpRequest.newBuilder(app(combined))
                .header("X-Expected-Account", accountId(owner).toString()).build(),
                HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
    }

    @Test
    void keepsEachRoutineDayAndTemplateIndependentAcrossSessions() throws Exception {
        var owner = signIn("routine-owner", "루틴 계정");
        var second = signIn("routine-owner", "루틴 계정");
        var other = signIn("routine-other", "다른 계정");
        String csrf = csrfToken(owner);
        String secondCsrf = csrfToken(second);
        when(clock.instant()).thenReturn(Instant.parse("2030-06-14T00:00:00Z"));
        String templates = "/api/planner/routine-templates";
        var example = json.readTree("""
                {"title":"기본 루틴","items":[
                  {"id":null,"title":"영어 읽기","repeat":"DAILY","startsLocalTime":null,"quantity":"10쪽"},
                  {"id":null,"title":"평일 정리","repeat":"WEEKDAYS","startsLocalTime":null,"quantity":null}]}
                """);
        var base = postPlanner(owner, csrf, templates, (ObjectNode) example);
        var alternate = postPlanner(owner, csrf, templates, ((ObjectNode) example).deepCopy().put("title", "오늘만 다른 루틴"));
        String useBase = json.createObjectNode().set("templateId", base.get("id")).toString();
        String useAlternate = json.createObjectNode().set("templateId", alternate.get("id")).toString();
        String defaults = "/api/planner/routine-default";
        assertThat(owner.write(defaults, "PUT", csrf, useBase).statusCode()).isEqualTo(200);
        assertError(other.write(defaults, "PUT", csrfToken(other), useBase), 404, "NOT_FOUND");
        String friday = "/api/planner/days/2030-06-14/routine";
        String useDefault = "{\"templateId\":null}";
        var first = owner.writeAsync(friday, "PUT", csrf, useDefault);
        var simultaneous = second.writeAsync(friday, "PUT", secondCsrf, useDefault);
        var day = json.readTree(first.get(10, TimeUnit.SECONDS).body());
        assertThat(json.readTree(simultaneous.get(10, TimeUnit.SECONDS).body())).isEqualTo(day);
        assertThat(day.get("entries")).hasSize(2);
        var daily = day.get("entries").get(0);
        String entry = friday.replace("/routine", "/routine-entries/") + daily.get("id").asString();
        String update = "{\"status\":\"DONE\",\"position\":1,\"quantity\":\"12쪽\",\"progressMemo\":\"14쪽부터\",\"expectedVersion\":1}";
        assertThat(owner.write(entry, "PATCH", csrf, update).statusCode()).isEqualTo(200);
        assertError(second.write(entry, "PATCH", secondCsrf, update), 409, "VERSION_CONFLICT");
        assertThat(owner.write(friday, "PUT", csrf, useAlternate).statusCode()).isEqualTo(200);
        var restored = json.readTree(owner.write(friday, "PUT", csrf, useBase).body());
        var panel = (ObjectNode) json.readTree(second.get(friday + "?includeTemplates=1").body());
        panel.remove("templates");
        assertThat(panel).isEqualTo(restored);
        var existing = restored.get("entries").get(1);
        assertThat(existing.get("id")).isEqualTo(daily.get("id"));
        assertThat(existing.get("status").asString()).isEqualTo("DONE");
        assertThat(existing.get("progressMemo").asString()).isEqualTo("14쪽부터");
        assertThat(owner.write(entry, "PATCH", csrf, "{\"status\":\"SKIPPED\",\"expectedVersion\":2}").statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM routine_snapshots WHERE owner_id = ?", Long.class, accountId(owner)))
                .isEqualTo(2);

        when(clock.instant()).thenReturn(Instant.parse("2030-06-15T00:00:00Z"));
        var weekend = json.readTree(second.write("/api/planner/days/2030-06-15/routine", "PUT", secondCsrf, useDefault).body());
        assertThat(weekend.get("templateId")).isEqualTo(base.get("id"));
        assertThat(weekend.get("entries")).hasSize(1);
        var next = weekend.get("entries").get(0);
        assertThat(next.get("quantity").asString()).isEqualTo("10쪽");
        assertThat(next.get("status").asString()).isEqualTo("PENDING");
        assertThat(next.get("progressMemo").isNull()).isTrue();
        assertThat(next.get("recentDate").asString()).isEqualTo("2030-06-14");
        assertThat(next.get("recentMemo").asString()).isEqualTo("14쪽부터");
        var withHistory = (ObjectNode) json.readTree(owner.get("/api/planner/days/2030-06-15/routine?includeTemplates=1").body());
        withHistory.remove("templates");
        assertThat(withHistory).isEqualTo(weekend);
        assertError(owner.write(entry, "PATCH", csrf, "{\"status\":\"DONE\",\"expectedVersion\":3}"), 400, "VALIDATION_FAILED");
    }

    @Test
    void rollsBackReflectionWithAStaleTaskAndKeepsFixedDatesAndWeeklyCompletions() throws Exception {
        var owner = signIn("reflection-owner", "회고 계정");
        String csrf = csrfToken(owner);
        when(clock.instant()).thenReturn(Instant.parse("2030-06-12T10:00:00Z"));
        var plan = json.createObjectNode().put("title", "첫 할 일").put("plannedDate", "2030-06-12")
                .put("dueAt", "2030-06-12T11:00:00Z").put("memo", "개인 메모");
        String tasks = "/api/planner/tasks";
        var first = postPlanner(owner, csrf, tasks, plan);
        var second = postPlanner(owner, csrf, tasks, plan.deepCopy().put("title", "둘째 할 일"));
        var completed = postPlanner(owner, csrf, tasks, plan.deepCopy().put("title", "완료할 일"));
        String completedId = completed.get("id").asString();
        assertThat(owner.write("/api/today/tasks/" + completedId, "PATCH", csrf, "{\"isCompleted\":true,\"expectedVersion\":1}")
                .statusCode()).isEqualTo(200);
        String path = "/api/planner/reflections/2030-06-12";
        String id = first.get("id").asString();
        var saved = json.createObjectNode().put("note", "내일 계속").put("targetDate", "2030-06-13");
        saved.putArray("moveTasks").addObject().put("taskId", id).put("expectedVersion", 1);
        var appointment = postPlanner(owner, csrf, "/api/planner/events",
                json.createObjectNode().put("title", "독서 모임").put("startsAt", "2030-06-12T01:00:00Z")
                        .putNull("endsAt").putNull("memo"));
        var stale = saved.deepCopy();
        stale.putArray("scheduleIds").add(UUID.randomUUID().toString());
        assertError(owner.putWithKey(path, UUID.randomUUID().toString(), csrf, stale.toString()), 409, "VERSION_CONFLICT");
        saved.putArray("scheduleIds").add(appointment.get("id").asString());
        var invalid = saved.deepCopy();
        ((tools.jackson.databind.node.ArrayNode) invalid.get("moveTasks")).addObject().put("taskId", second.get("id").asString()).put("expectedVersion", 2);
        String key = UUID.randomUUID().toString();
        assertError(owner.write(path, "PUT", csrf, saved.toString()), 400, "VALIDATION_FAILED");
        assertError(owner.putWithKey(path, key, csrf, invalid.toString()), 409, "VERSION_CONFLICT");
        assertError(owner.get(path), 404, "NOT_FOUND");
        assertThat(json.readTree(owner.get(tasks + "/" + id).body())).isEqualTo(first);
        var response = owner.putWithKey(path, key, csrf, saved.toString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(json.readTree(owner.putWithKey(path, key, csrf, saved.toString()).body())).isEqualTo(json.readTree(response.body()));
        assertThat(owner.putWithKey(path, UUID.randomUUID().toString(), csrf, saved.toString()).statusCode()).isEqualTo(200);
        var snapshot = json.readTree(owner.get(path).body());
        assertThat(snapshot.path("scheduleIds")).isEqualTo(saved.get("scheduleIds"));
        assertThat(snapshot.path("movedTasks").get(0).path("title").asString()).isEqualTo("첫 할 일");
        saved.remove("scheduleIds");
        assertThat(owner.putWithKey(path, UUID.randomUUID().toString(), csrf, saved.toString()).statusCode()).isEqualTo(200);
        assertThat(json.readTree(owner.get(path).body()).path("scheduleIds")).isEqualTo(snapshot.path("scheduleIds"));
        var moved = json.readTree(owner.get(tasks + "/" + id).body());
        assertThat(moved.get("plannedDate").asString()).isEqualTo("2030-06-13");
        assertThat(moved.get("dueAt")).isEqualTo(first.get("dueAt"));
        assertThat(moved.get("memo")).isEqualTo(first.get("memo"));
        assertThat(moved.get("version").asInt()).isEqualTo(2);
        assertThat(json.readTree(owner.get(path + "/candidates").body()).get("candidates")).containsExactly(second);
        var week = json.readTree(owner.get("/api/planner/weeks/2030-06-12").body());
        assertThat(week.get("weekStart").asString()).isEqualTo("2030-06-10");
        assertThat(week.get("days").get(2).get("completed").asInt()).isEqualTo(1);
    }

    @Test
    void publishesOnlyReviewedTaskFieldsAndWithdrawsThemAcrossMembershipChanges() throws Exception {
        var leader = signIn("share-leader", "팀장");
        var owner = signIn("share-owner", "공유한 멤버");
        var viewer = signIn("share-viewer", "보는 멤버");
        var outsider = signIn("share-other", "외부인");
        String leadCsrf = csrfToken(leader);
        String ownerCsrf = csrfToken(owner);
        String viewCsrf = csrfToken(viewer);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(owner.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), ownerCsrf)
                .statusCode()).isEqualTo(200);
        assertThat(viewer.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), viewCsrf)
                .statusCode()).isEqualTo(200);
        String viewerId = membershipId(leader, team, 2);
        String ownerId = membershipId(leader, team, 1);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String shares = meeting + "/shared-tasks";
        String tasks = "/api/planner/tasks";
        var plan = json.createObjectNode().put("title", "확정한 준비").putNull("plannedDate")
                .put("dueAt", "2030-06-12T11:27:49Z").put("memo", "공개하면 안 되는 메모");
        var task = postPlanner(owner, ownerCsrf, tasks, plan);
        String taskPath = tasks + "/" + task.get("id").asString();
        var preview = json.createObjectNode().set("sourceTaskId", task.get("id"));
        preview.put("shareDueAt", true).put("expectedTitle", "확정한 준비").set("expectedDueAt", task.get("dueAt"));
        String key = UUID.randomUUID().toString();
        assertError(outsider.get(shares), 404, "NOT_FOUND");
        assertError(viewer.postWithKey(shares, key, viewCsrf, preview.toString()), 404, "NOT_FOUND");
        assertError(owner.postWithKey(shares, key, ownerCsrf, preview.deepCopy().put("expectedTitle", "오래된 제목").toString()),
                409, "VERSION_CONFLICT");
        var submitted = owner.postWithKeyAsync(shares, key, ownerCsrf, preview.toString());
        var retried = owner.postWithKeyAsync(shares, key, ownerCsrf, preview.toString());
        var one = submitted.get(10, TimeUnit.SECONDS);
        var two = retried.get(10, TimeUnit.SECONDS);
        assertThat(List.of(one.statusCode(), two.statusCode())).containsExactlyInAnyOrder(200, 201);
        assertPrivateNoStore(one);
        var shared = json.readTree(one.body());
        assertThat(json.readTree(two.body())).isEqualTo(shared);
        assertThat(shared.propertyNames()).containsExactlyInAnyOrder("id", "sharedByMembershipId", "title", "dueAt", "sharedAt");
        assertThat(shared.get("dueAt")).isEqualTo(task.get("dueAt"));
        assertThat(json.readTree(viewer.get(shares).body()).get("items")).containsExactly(shared);
        String publicPath = shares + "/" + shared.get("id").asString();
        assertThat(json.readTree(viewer.get(publicPath).body())).isEqualTo(shared);
        assertError(viewer.write(publicPath, "DELETE", viewCsrf, null), 403, "FORBIDDEN");

        var repeat = owner.postWithKey(shares, UUID.randomUUID().toString(), ownerCsrf, preview.toString());
        assertThat(repeat.statusCode()).isEqualTo(200);
        assertThat(json.readTree(repeat.body())).isEqualTo(shared);
        var withoutDue = preview.deepCopy().put("shareDueAt", false).putNull("expectedDueAt");
        assertError(owner.postWithKey(shares, UUID.randomUUID().toString(), ownerCsrf, withoutDue.toString()),
                409, "SHARE_ALREADY_PUBLISHED");

        var updatedPlan = plan.deepCopy().put("title", "내 원본만 변경").putNull("dueAt").put("isCompleted", true).put("expectedVersion", 1);
        assertThat(owner.write(taskPath, "PUT", ownerCsrf, updatedPlan.toString()).statusCode()).isEqualTo(200);
        assertError(owner.postWithKey(shares, UUID.randomUUID().toString(), ownerCsrf,
                withoutDue.deepCopy().put("expectedTitle", "내 원본만 변경").toString()), 409, "SHARE_ALREADY_PUBLISHED");
        assertThat(json.readTree(owner.postWithKey(shares, key, ownerCsrf, preview.toString()).body())).isEqualTo(shared);
        assertThat(json.readTree(viewer.get(publicPath).body())).isEqualTo(shared);
        assertThat(leader.write(team + "/members/" + viewerId, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(viewer.get(shares), 404, "NOT_FOUND");
        assertError(viewer.get(publicPath), 404, "NOT_FOUND");
        assertThat(owner.write(publicPath, "DELETE", ownerCsrf, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(leader.get(shares).body()).get("items")).isEmpty();
        assertError(leader.get(publicPath), 404, "NOT_FOUND");
        var original = json.readTree(owner.get(taskPath).body());
        assertThat(original.get("title").asString()).isEqualTo("내 원본만 변경");
        assertThat(original.get("memo").asString()).isEqualTo("공개하면 안 되는 메모");
        assertThat(original.get("completedAt").isNull()).isFalse();

        var fresh = preview.deepCopy().put("expectedTitle", "내 원본만 변경").put("shareDueAt", false).putNull("expectedDueAt");
        var sharedAgain = postPlanner(owner, ownerCsrf, shares, fresh);
        assertThat(sharedAgain.get("dueAt").isNull()).isTrue();
        String nextPublicPath = shares + "/" + sharedAgain.get("id").asString();
        assertThat(leader.write(team + "/members/" + ownerId, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(owner.get(shares), 404, "NOT_FOUND");
        assertError(leader.get(nextPublicPath), 404, "NOT_FOUND");
        assertThat(owner.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), ownerCsrf)
                .statusCode()).isEqualTo(200);
        assertThat(json.readTree(owner.get(shares).body()).get("items")).isEmpty();
    }

    @Test
    void changesMeetingAvailabilityWithoutReplacingRemindersUntilScheduleIsConfirmed() throws Exception {
        var leader = signIn("coordination-schedule-leader", "팀장");
        var member = signIn("coordination-schedule-member", "팀원");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T10:00:00Z"));
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        registerPush(member, memberCsrf, pushBody("https://push.example.test/coordination-schedule"));
        setReminder(member, memberCsrf, meeting, true);
        String availability = meeting + "/availability";
        var first = member.write(availability + "/me", "PUT", memberCsrf,
                "{\"candidateTimes\":[\"2030-01-01T20:00:00+09:00\"]}");
        assertThat(first.statusCode()).isEqualTo(200);
        assertPrivateNoStore(first);
        assertThat(json.readTree(first.body()).get("membershipId").asString()).isEqualTo(membershipId(member, team, 1));
        assertThat(reminderJobs(meeting)).isEmpty();
        assertError(member.write(meeting + "/schedule", "PUT", memberCsrf,
                scheduleWrite("2030-01-01T11:00:00Z", null, 1)), 403, "FORBIDDEN");
        updateSchedule(leader, leadCsrf, meeting, scheduleWrite("2030-01-01T11:00:00Z", null, 1));
        assertThat(reminderJobs(meeting)).singleElement().satisfies(job ->
                assertThat(job.dueAt()).isEqualTo(Instant.parse("2030-01-01T10:50:00Z")));
        assertThat(member.write(availability + "/me", "PUT", memberCsrf,
                "{\"candidateTimes\":[\"2030-01-01T12:00:00Z\"]}").statusCode()).isEqualTo(200);
        var visible = json.readTree(leader.get(availability).body()).get("items");
        assertThat(visible).hasSize(1);
        assertThat(visible.get(0).get("candidateTimes").get(0).asString()).isEqualTo("2030-01-01T12:00:00Z");
        assertThat(reminderJobs(meeting)).hasSize(1);
        assertError(leader.write(meeting + "/schedule", "PUT", leadCsrf,
                scheduleWrite("2030-01-01T12:00:00Z", null, 1)), 409, "VERSION_CONFLICT");
        updateSchedule(leader, leadCsrf, meeting, scheduleWrite("2030-01-01T12:00:00Z", null, 2));
        assertThat(reminderJobs(meeting)).hasSize(2).anySatisfy(job -> {
            assertThat(job.status()).isEqualTo("PENDING");
            assertThat(job.dueAt()).isEqualTo(Instant.parse("2030-01-01T11:50:00Z"));
        }).anySatisfy(job -> assertThat(job.status()).isEqualTo("CANCELED"));
        assertThat(member.write(availability + "/me", "PUT", memberCsrf, "{\"candidateTimes\":[]}")
                .statusCode()).isEqualTo(200);
        assertThat(json.readTree(leader.get(availability).body()).get("items")).isEmpty();
    }

    @Test
    void confirmsAttendanceAndPublishesImmutableMinutesWithoutSharingTheDraft() throws Exception {
        var leader = signIn("coordination-minutes-leader", "팀장");
        var absent = signIn("coordination-minutes-absent", "불참 팀원");
        var unknown = signIn("coordination-minutes-unknown", "미확인 팀원");
        var outsider = signIn("coordination-minutes-outsider", "외부인");
        String leadCsrf = csrfToken(leader);
        String absentCsrf = csrfToken(absent);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(absent.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), absentCsrf)
                .statusCode()).isEqualTo(200);
        assertThat(unknown.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), csrfToken(unknown))
                .statusCode()).isEqualTo(200);
        String absentId = membershipId(absent, team, 1);
        String path = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String attendance = path + "/attendance";
        String minutes = path + "/minutes";
        String draftPath = minutes + "/draft";
        var attendanceWrite = json.createObjectNode().put("expectedVersion", 1).put("confirmed", false);
        attendanceWrite.putArray("entries").addObject().put("membershipId", absentId).put("status", "ABSENT");
        assertError(absent.write(attendance, "PUT", absentCsrf, attendanceWrite.toString()), 403, "FORBIDDEN");
        var tentative = leader.write(attendance, "PUT", leadCsrf, attendanceWrite.toString());
        assertThat(tentative.statusCode()).isEqualTo(200);
        assertThat(json.readTree(tentative.body()).get("confirmedAt").isNull()).isTrue();
        attendanceWrite.put("confirmed", true);
        assertError(leader.write(attendance, "PUT", leadCsrf, attendanceWrite.toString()), 409, "VERSION_CONFLICT");
        var confirmed = leader.write(attendance, "PUT", leadCsrf, attendanceWrite.put("expectedVersion", 2).toString());
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(json.readTree(confirmed.body()).get("confirmedAt").isString()).isTrue();
        assertThat(json.readTree(confirmed.body()).get("entries")).hasSize(3);
        var own = json.readTree(absent.get(attendance).body()).get("entries");
        assertThat(own).singleElement().satisfies(entry -> {
            assertThat(entry.get("membershipId").asString()).isEqualTo(absentId);
            assertThat(entry.get("status").asString()).isEqualTo("ABSENT");
        });
        assertThat(json.readTree(unknown.get(attendance).body()).get("entries")).singleElement()
                .satisfies(entry -> assertThat(entry.get("status").asString()).isEqualTo("UNKNOWN"));
        assertError(outsider.get(attendance), 404, "NOT_FOUND");

        var template = registerMaterial(leader, leadCsrf, path, TEMPLATE_MATERIAL);
        var draftWrite = json.createObjectNode().put("expectedVersion", 1).put("title", "합의한 내용")
                .put("notes", "팀장만 보는 메모").put("decision", "다음 주 다시 검토")
                .put("templateMaterialId", template.get("id").asString()).put("assigneeMembershipId", absentId)
                .put("dueAt", "2030-01-02T00:00:00Z").put("nextStartsAt", "2030-01-03T00:00:00Z");
        var draftSaved = leader.write(draftPath, "PUT", leadCsrf, draftWrite.toString());
        assertThat(draftSaved.statusCode()).isEqualTo(200);
        var draft = json.readTree(draftSaved.body());
        assertThat(draft.get("content").get("templateTitle").asString()).isEqualTo("지난 발표 양식");
        assertError(absent.get(draftPath), 403, "FORBIDDEN");
        assertError(absent.get(minutes), 404, "NOT_FOUND");
        var publish = json.createObjectNode().put("draftId", draft.get("id").asString())
                .put("expectedDraftVersion", 2).put("notifyAbsent", false);
        String key = UUID.randomUUID().toString();
        assertError(leader.postWithKey(minutes, key, leadCsrf, publish.toString()), 409, "INVALID_MEETING_STATE");
        assertThat(leader.postWithKey(path + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "회차 마무리 기록", List.of(), "")).statusCode()).isEqualTo(201);
        var published = leader.postWithKeyAsync(minutes, key, leadCsrf, publish.toString());
        var repeated = leader.postWithKeyAsync(minutes, UUID.randomUUID().toString(), leadCsrf, publish.toString());
        var first = published.get(10, TimeUnit.SECONDS);
        var second = repeated.get(10, TimeUnit.SECONDS);
        assertThat(List.of(first.statusCode(), second.statusCode())).containsExactlyInAnyOrder(200, 201);
        assertThat(json.readTree(first.body())).isEqualTo(json.readTree(second.body()));
        assertThat(first.body()).contains("다음 주 다시 검토", "불참 팀원", "2030-01-02T00:00:00Z", "2030-01-03T00:00:00Z")
                .doesNotContain("팀장만 보는 메모");
        assertThat(json.readTree(absent.get(minutes).body())).isEqualTo(json.readTree(first.body()));
        assertError(outsider.get(minutes), 404, "NOT_FOUND");
        assertThat(leader.write(draftPath, "PUT", leadCsrf, draftWrite.put("expectedVersion", 2)
                .put("decision", "후속 검토").toString()).statusCode()).isEqualTo(200);
        assertThat(json.readTree(leader.postWithKey(minutes, key, leadCsrf, publish.toString()).body()))
                .isEqualTo(json.readTree(first.body()));
        assertThat(json.readTree(absent.get(minutes).body())).isEqualTo(json.readTree(first.body()));
        assertError(leader.postWithKey(minutes, key, leadCsrf, publish.put("expectedDraftVersion", 3).toString()),
                409, "IDEMPOTENCY_KEY_REUSED");
        var newer = leader.postWithKey(minutes, UUID.randomUUID().toString(), leadCsrf, publish.toString());
        assertThat(newer.statusCode()).isEqualTo(201);
        assertThat(json.readTree(absent.get(minutes).body())).isEqualTo(json.readTree(newer.body()));
        assertThat(reminderJobs(path)).isEmpty();
    }

    @Test
    void publishesSelectedAndScheduledNoticesWithPerAccountReadAndCurrentMembership() throws Exception {
        Instant now = Instant.parse("2030-05-10T01:00:00Z");
        when(clock.instant()).thenReturn(now);
        var leader = signIn("notice-leader", "공지 팀장");
        var selected = signIn("notice-selected", "선택 멤버");
        var removed = signIn("notice-removed", "제외 멤버");
        var outsider = signIn("notice-outsider", "외부인");
        String leaderCsrf = csrfToken(leader);
        String selectedCsrf = csrfToken(selected);
        String removedCsrf = csrfToken(removed);
        String team = createTeamPath(leader, leaderCsrf);
        assertThat(selected.acceptInvitation(issue(leader, team + "/invitations", leaderCsrf).token(), selectedCsrf)
                .statusCode()).isEqualTo(200);
        assertThat(removed.acceptInvitation(issue(leader, team + "/invitations", leaderCsrf).token(), removedCsrf)
                .statusCode()).isEqualTo(200);
        String selectedId = ownMembershipId(selected, team);
        String removedId = ownMembershipId(removed, team);
        var selectedDevice = registerPush(selected, selectedCsrf, pushBody("https://push.example.test/notice-selected"));
        registerPush(removed, removedCsrf, pushBody("https://push.example.test/notice-removed"));
        String meeting = createMeetingPath(leader, leaderCsrf, team, UNSCHEDULED_MEETING);
        String otherMeeting = createMeetingPath(outsider, csrfToken(outsider),
                createTeamPath(outsider, csrfToken(outsider)), UNSCHEDULED_MEETING);
        var chat = leader.postWithKey(meeting + "/chat", UUID.randomUUID().toString(), leaderCsrf, "{\"body\":\"복습 자료\"}");
        assertThat(chat.statusCode()).isEqualTo(201);
        String sourceId = json.readTree(chat.body()).get("id").asString();
        String noticePath = meeting + "/notices";
        var request = json.createObjectNode().put("title", "선택 공지").put("body", "복습 자료를 봐 주세요")
                .put("audience", "SELECTED").putNull("deliverAt").put("sourceMessageId", sourceId);
        request.putArray("membershipIds").add(selectedId);
        assertError(selected.postWithKey(noticePath, UUID.randomUUID().toString(), selectedCsrf, request.toString()),
                403, "FORBIDDEN");
        assertError(outsider.postWithKey(otherMeeting + "/notices", UUID.randomUUID().toString(), csrfToken(outsider),
                request.toString()), 400, "VALIDATION_FAILED");
        String key = UUID.randomUUID().toString();
        var accepted = leader.postWithKey(noticePath, key, leaderCsrf, request.toString());
        assertThat(accepted.statusCode()).isEqualTo(202);
        var sent = json.readTree(accepted.body());
        assertThat(sent.path("sourceMessageId").asString()).isEqualTo(sourceId);
        assertThat(sent.path("recipientCount").asInt()).isEqualTo(1);
        assertThat(jdbc.queryForList("""
                SELECT a.subscription_id FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id = a.recipient_id
                WHERE r.dispatch_id = ? AND a.status = 'PENDING'
                """, UUID.class, UUID.fromString(sent.path("id").asString()))).containsExactly(selectedDevice);
        assertThat(json.readTree(leader.postWithKey(noticePath, key, leaderCsrf, request.toString()).body())).isEqualTo(sent);
        assertThat(json.readTree(leader.get("/api/notices").body()).path("items")).isEmpty();
        assertThat(json.readTree(removed.get("/api/notices").body()).path("items")).isEmpty();
        var firstInbox = selected.get("/api/notices");
        var counts = selected.get("/api/inbox/unread-count");
        assertPrivateNoStore(counts);
        assertThat(json.readTree(counts.body()).path("viewer").asString()).isEqualTo(accountId(selected).toString());
        assertThat(json.readTree(counts.body()).path("notices").asInt()).isOne();
        assertThat(json.readTree(removed.get("/api/inbox/unread-count").body()).path("notices").asInt()).isZero();
        assertPrivateNoStore(firstInbox);
        var inbox = json.readTree(firstInbox.body());
        assertThat(inbox.path("unreadCount").asInt()).isEqualTo(1);
        String readPath = "/api/notices/" + inbox.path("items").get(0).path("id").asString() + "/read";
        assertError(removed.write(readPath, "PUT", removedCsrf, null), 404, "NOT_FOUND");
        var read = selected.write(readPath, "PUT", selectedCsrf, null);
        assertThat(json.readTree(selected.get("/api/inbox/unread-count").body()).path("notices").asInt()).isZero();
        assertThat(read.statusCode()).isEqualTo(200);
        var firstReadAt = json.readTree(read.body()).path("readAt").asString();

        request.put("audience", "TEAM").put("deliverAt", now.plusSeconds(180).toString()).putArray("membershipIds");
        var canceled = leader.postWithKey(noticePath, UUID.randomUUID().toString(), leaderCsrf,
                request.put("title", "취소할 공지").toString());
        assertThat(canceled.statusCode()).isEqualTo(202);
        var waiting = leader.postWithKey(noticePath, UUID.randomUUID().toString(), leaderCsrf,
                request.put("title", "예약한 팀 공지").toString());
        assertThat(waiting.statusCode()).isEqualTo(202);
        assertThat(json.readTree(waiting.body()).path("status").asString()).isEqualTo("PENDING");
        String canceledPath = team + "/notices/" + json.readTree(canceled.body()).path("id").asString();
        assertThat(leader.write(canceledPath, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(leader.write(team + "/members/" + removedId, "DELETE", leaderCsrf, null).statusCode()).isEqualTo(204);
        assertThat(notices.publishNext()).isFalse();
        when(clock.instant()).thenReturn(now.plusSeconds(181));
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(notices::publishNext);
            var second = workers.submit(notices::publishNext);
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS))).contains(true);
        }
        assertThat(notices.publishNext()).isFalse();
        assertThat(json.readTree(selected.write(readPath, "PUT", selectedCsrf, null).body()).path("readAt").asString())
                .isEqualTo(firstReadAt);
        var page = json.readTree(selected.get("/api/notices?limit=1").body());
        assertThat(page.path("unreadCount").asInt()).isEqualTo(1);
        assertThat(page.path("items").get(0).path("title").asString()).isEqualTo("예약한 팀 공지");
        var older = json.readTree(selected.get("/api/notices?limit=1&cursor=" + page.path("nextCursor").asString()).body());
        assertThat(older.path("items").get(0).path("title").asString()).isEqualTo("선택 공지");
        assertThat(json.readTree(leader.get("/api/notices").body()).path("items")).hasSize(1);
        assertThat(json.readTree(removed.get("/api/notices").body()).path("items")).isEmpty();
        assertThat(json.readTree(leader.get(team + "/notices").body()).path("items")).hasSize(3);
        String waitingId = json.readTree(waiting.body()).path("id").asString();
        assertError(leader.write(team + "/notices/" + waitingId, "DELETE", leaderCsrf, null), 409, "NOTICE_ALREADY_PUBLISHED");
        assertError(removed.get(meeting), 404, "NOT_FOUND");
    }

    @Test
    void publishesAbsentMinutesOncePerPublicationAndKeepsTheExactVersion() throws Exception {
        var leader = signIn("notice-minutes-leader", "회의록 팀장");
        var absent = signIn("notice-minutes-absent", "확정 불참");
        var unknown = signIn("notice-minutes-unknown", "미확인");
        var removed = signIn("notice-minutes-removed", "제외된 불참");
        String csrf = csrfToken(leader);
        String team = createTeamPath(leader, csrf);
        for (var member : List.of(absent, unknown, removed)) {
            assertThat(member.acceptInvitation(issue(leader, team + "/invitations", csrf).token(), csrfToken(member))
                    .statusCode()).isEqualTo(200);
        }
        String meeting = createMeetingPath(leader, csrf, team, UNSCHEDULED_MEETING);
        String minutes = meeting + "/minutes";
        String removedId = ownMembershipId(removed, team);
        var attendance = json.createObjectNode().put("expectedVersion", 1).put("confirmed", false);
        var entries = attendance.putArray("entries");
        for (var member : List.of(absent, removed)) {
            entries.addObject().put("membershipId", ownMembershipId(member, team)).put("status", "ABSENT");
        }
        assertThat(leader.write(meeting + "/attendance", "PUT", csrf, attendance.toString()).statusCode()).isEqualTo(200);
        var draft = json.createObjectNode().put("expectedVersion", 1).put("title", "합의한 회의록")
                .put("notes", "팀장 메모").put("decision", "원래 결정").putNull("templateMaterialId")
                .putNull("assigneeMembershipId").putNull("dueAt").putNull("nextStartsAt");
        var saved = leader.write(minutes + "/draft", "PUT", csrf, draft.toString());
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(leader.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), csrf,
                finalizationWrite(1, "회차 마무리", List.of(), "")).statusCode()).isEqualTo(201);
        var request = json.createObjectNode().put("draftId", json.readTree(saved.body()).path("id").asString())
                .put("expectedDraftVersion", 2).put("notifyAbsent", true);
        String key = UUID.randomUUID().toString();
        assertError(leader.postWithKey(minutes, key, csrf, request.toString()), 409, "ATTENDANCE_NOT_CONFIRMED");
        assertError(absent.get(minutes), 404, "NOT_FOUND");
        assertThat(leader.write(meeting + "/attendance", "PUT", csrf,
                attendance.put("confirmed", true).put("expectedVersion", 2).toString()).statusCode()).isEqualTo(200);
        assertThat(leader.write(team + "/members/" + removedId, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        var published = leader.postWithKey(minutes, key, csrf, request.toString());
        assertThat(published.statusCode()).isEqualTo(201);
        String publishedId = json.readTree(published.body()).path("id").asString();
        assertThat(leader.postWithKey(minutes, UUID.randomUUID().toString(), csrf, request.toString()).statusCode()).isEqualTo(200);
        String absentPath = minutes + "/" + publishedId + "/absent-notice";
        var repeat = leader.postWithKey(absentPath, UUID.randomUUID().toString(), csrf, null);
        assertThat(repeat.statusCode()).isEqualTo(202);
        assertThat(json.readTree(repeat.body()).path("recipientCount").asInt()).isEqualTo(1);
        assertThat(json.readTree(absent.get("/api/notices").body()).path("items")).singleElement()
                .satisfies(item -> assertThat(item.path("publicationId").asString()).isEqualTo(publishedId));
        for (var untouched : List.of(leader, unknown, removed)) {
            assertThat(json.readTree(untouched.get("/api/notices").body()).path("items")).isEmpty();
        }
        assertThat(leader.write(minutes + "/draft", "PUT", csrf,
                draft.put("expectedVersion", 2).put("decision", "수정한 결정").toString()).statusCode()).isEqualTo(200);
        var newest = leader.postWithKey(minutes, UUID.randomUUID().toString(), csrf,
                request.put("expectedDraftVersion", 3).put("notifyAbsent", false).toString());
        assertThat(newest.statusCode()).isEqualTo(201);
        assertThat(absent.get(minutes).body()).contains("수정한 결정");
        assertThat(absent.get(minutes + "/" + publishedId).body()).contains("원래 결정").doesNotContain("수정한 결정");
        assertError(removed.get(minutes + "/" + publishedId), 404, "NOT_FOUND");
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.oneul.shareroom.support.application.SupportTickets support;

    @Test
    void generalTicketsArePrivateAndReplyableWithoutTeamMembership() throws Exception {
        var requester = signIn("general-requester", "일반 사용자");
        var operator = signIn("general-operator", "다른 팀 운영자");
        var master = signIn("general-master", "서비스 관리자");
        UUID masterId = accountId(master);
        String path = "/api/support/tickets";
        var team = createTeamPath(operator, csrfToken(operator));
        jdbc.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", accountId(operator), pathId(team));
        var draft = json.createObjectNode().putNull("teamId").putNull("meetingId").put("title","계정 문의")
                .put("body","사용 문의").put("category","ACCESS");
        var response = requester.postWithKey(path, UUID.randomUUID().toString(), csrfToken(requester), draft.toString());
        assertThat(response.statusCode()).isEqualTo(201);
        UUID id = UUID.fromString(json.readTree(response.body()).path("id").asString());
        assertError(operator.get("/api/operator/tickets/" + id), 404, "NOT_FOUND");
        assertThat(operator.get("/api/operator/tickets").body()).doesNotContain(id.toString());
        assertThat(support.list(masterId,true,null,null,null,com.oneul.shareroom.support.OpsPage.parse(null,"30")).items())
                .anyMatch(t -> t.id().equals(id));
        assertThat(support.view(masterId,true,id).teamId()).isNull();
        support.reply(masterId,true,id,UUID.randomUUID(),
                new com.oneul.shareroom.support.domain.Ticket.ReplyWrite("확인했어요",true));
        assertThat(requester.get(path).body()).contains("확인했어요","CLOSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM operator_audit_events WHERE ticket_id=?",Integer.class,id))
                .isEqualTo(2);
    }

    @Test
    void investigatesScopedSupportTicketsAndKeepsDeliveryAndLeaderReviewHistory() throws Exception {
        var leader = signIn("ops-leader", "운영 검증 팀장");
        var member = signIn("ops-customer", "문의 멤버");
        var operator = signIn("ops-operator", "서비스 운영자");
        var otherLeader = signIn("ops-foreign-leader", "다른 팀장");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String opsCsrf = csrfToken(operator);
        String foreignCsrf = csrfToken(otherLeader);
        String team = createTeamPath(leader, leadCsrf);
        String otherTeam = createTeamPath(otherLeader, foreignCsrf);
        UUID teamId = pathId(team);
        UUID account = UUID.fromString(json.readTree(operator.get("/api/me").body()).path("id").asString());
        jdbc.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", account, teamId);
        assertThat(json.readTree(operator.get("/api/me").body()).path("operator").asBoolean()).isTrue();
        for (String join : List.of(team, otherTeam)) {
            var invite = join.equals(team) ? issue(leader, join + "/invitations", leadCsrf)
                    : issue(otherLeader, join + "/invitations", foreignCsrf);
            assertThat(member.acceptInvitation(invite.token(), memberCsrf).statusCode()).isEqualTo(200);
        }
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String foreignMeeting = createMeetingPath(otherLeader, foreignCsrf, otherTeam, UNSCHEDULED_MEETING);
        var time = Instant.now().plusSeconds(7200).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        updateSchedule(leader, leadCsrf, meeting, scheduleWrite(time.toString(), null, 1));
        updateSchedule(leader, leadCsrf, meeting, scheduleWrite(time.plusSeconds(1800).toString(), null, 2));
        registerPush(member, memberCsrf, pushBody("https://push.example.test/operations-customer"));
        assertThat(member.write(meeting + "/reminder", "PUT", memberCsrf, REMINDER_ON).statusCode()).isEqualTo(200);
        UUID reminder = jdbc.queryForObject("SELECT id FROM reminder_jobs WHERE meeting_id = ?", UUID.class, pathId(meeting));
        jdbc.update("UPDATE reminder_jobs SET status = 'FAILED', attempt_count = 1, last_error_code = 'HTTP_503' WHERE id = ?", reminder);
        UUID foreignDelivery = failNoticeDelivery(otherLeader, foreignCsrf, foreignMeeting);
        UUID notice = failNoticeDelivery(leader, leadCsrf, meeting);

        String customerPath = "/api/support/tickets";
        var draft = json.createObjectNode().put("teamId", teamId.toString()).put("meetingId", pathId(meeting).toString())
                .put("category", "PUSH_MISSING").put("title", "시작 알림을 못 받았어요").put("body", "예약 시간에 표시되지 않았어요");
        String key = UUID.randomUUID().toString();
        assertError(member.postWithKey(customerPath, key, memberCsrf,
                draft.deepCopy().put("meetingId", pathId(foreignMeeting).toString()).toString()), 404, "NOT_FOUND");
        var created = member.postWithKey(customerPath, key, memberCsrf, draft.toString());
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(member.postWithKey(customerPath, key, memberCsrf, draft.toString()).statusCode()).isEqualTo(200);
        UUID ticket = UUID.fromString(json.readTree(created.body()).path("id").asString());
        String ops = "/api/operator/tickets/" + ticket;
        var foreignTicket = member.postWithKey(customerPath, UUID.randomUUID().toString(), memberCsrf,
                draft.deepCopy().put("teamId", pathId(otherTeam).toString()).put("meetingId", pathId(foreignMeeting).toString()).toString());
        assertThat(foreignTicket.statusCode()).isEqualTo(201);
        assertThat(json.readTree(leader.get(customerPath).body()).path("items")).isEmpty();
        assertError(leader.get("/api/operator/tickets"), 403, "FORBIDDEN");
        assertError(operator.get("/api/operator/tickets/" + json.readTree(foreignTicket.body()).path("id").asString()), 404, "NOT_FOUND");
        assertError(operator.get("/api/operator/runs/" + foreignDelivery), 404, "NOT_FOUND");
        assertError(operator.postWithKey(ops + "/deliveries/" + foreignDelivery + "/retry", UUID.randomUUID().toString(), opsCsrf, null),
                404, "NOT_FOUND");
        var overview = operator.get("/api/operator/overview");
        assertThat(overview.statusCode()).isEqualTo(200);
        assertPrivateNoStore(overview);
        assertThat(overview.body()).doesNotContain(foreignDelivery.toString(),
                json.readTree(foreignTicket.body()).path("id").asString(), "시작 알림을 못 받았어요");
        var summary = json.readTree(overview.body());
        assertThat(summary.path("viewerId").asString()).isEqualTo(account.toString());
        assertThat(Instant.parse(summary.path("asOf").asString())).isNotNull();
        assertThat(summary.at("/unanswered/count").asLong()).isEqualTo(1);
        assertThat(summary.at("/unanswered/oldestId").asString()).isEqualTo(ticket.toString());
        assertThat(summary.at("/failedDeliveries/count").asLong()).isEqualTo(2);
        assertThat(summary.has("traffic")).isFalse();
        assertThat(summary.at("/automation/serviceWide").asBoolean()).isFalse();
        assertThat(summary.at("/automation/failed").asLong()).isEqualTo(2);
        assertThat(json.readTree(operator.get("/api/operator/runs?status=FAILED").body()).path("items").size()).isEqualTo(2);
        assertThat(json.readTree(operator.get("/api/operator/tickets?category=PUSH_MISSING&scope=TEAM").body())
                .path("items").size()).isEqualTo(1);
        assertThat(json.readTree(operator.get("/api/operator/tickets?scope=GENERAL").body()).path("items").size()).isZero();
        assertError(operator.get("/api/operator/tickets?scope=ALL"), 400, "VALIDATION_FAILED");
        assertThat(summary.at("/failedDeliveries/oldestId").asString()).isEqualTo(notice.toString());
        assertThat(summary.has("ai")).isFalse();
        assertThat(summary.has("activeIncidents")).isFalse();
        assertError(leader.get("/api/operator/overview"), 403, "FORBIDDEN");
        assertPrivateNoStore(operator.get(ops));
        var timeline = operator.get(ops + "/timeline");
        assertThat(timeline.statusCode()).isEqualTo(200);
        assertThat(timeline.body()).contains("MEETING_UPDATED", "scheduleRevision", "HTTP_503", "UNKNOWN")
                .doesNotContain("operations-customer", PUSH_AUTH, foreignDelivery.toString());
        assertThat(json.readTree(timeline.body()).path("deliveries")).hasSize(2);

        String retry = ops + "/deliveries/" + reminder + "/retry";
        String retryKey = UUID.randomUUID().toString();
        var requeued = operator.postWithKey(retry, retryKey, opsCsrf, null);
        assertThat(requeued.statusCode()).isEqualTo(202);
        assertThat(json.readTree(requeued.body()).path("state").asString()).isEqualTo("PENDING");
        assertThat(operator.postWithKey(retry, retryKey, opsCsrf, null).statusCode()).isEqualTo(202);
        assertError(operator.postWithKey(retry, UUID.randomUUID().toString(), opsCsrf, null), 409, "DELIVERY_NOT_RETRYABLE");
        String runPath = "/api/operator/runs/" + notice;
        var remaining = json.readTree(operator.get("/api/operator/overview").body()).path("failedDeliveries");
        assertThat(remaining.path("count").asLong()).isEqualTo(1);
        assertThat(remaining.path("oldestId").asString()).isEqualTo(notice.toString());
        var review = operator.postWithKey(runPath + "/review-requests", UUID.randomUUID().toString(), opsCsrf,
                "{\"reason\":\"ATTENDANCE_UNCONFIRMED\",\"message\":\"참석 기록을 확인해 주세요\"}");
        assertThat(review.statusCode()).isEqualTo(201);
        String reviewId = json.readTree(review.body()).path("id").asString();
        assertThat(json.readTree(operator.get("/api/operator/runs?status=WAITING_LEADER").body()).path("items")).hasSize(1);
        String reviewPath = team + "/review-requests/" + reviewId + "/resolved";
        assertError(member.write(reviewPath, "PUT", memberCsrf, null), 403, "FORBIDDEN");
        assertError(leader.write(reviewPath, "PUT", leadCsrf, null), 409, "REVIEW_NOT_READY");
        assertThat(json.readTree(leader.get(team + "/review-requests").body()).path("items")).hasSize(1);
        var attendance = json.createObjectNode().put("expectedVersion", 1).put("confirmed", true);
        attendance.putArray("entries").addObject().put("membershipId", ownMembershipId(member, team)).put("status", "PRESENT");
        assertThat(leader.write(meeting + "/attendance", "PUT", leadCsrf, attendance.toString()).statusCode()).isEqualTo(200);
        assertThat(leader.write(reviewPath, "PUT", leadCsrf, null).statusCode()).isEqualTo(200);
        var history = operator.get(runPath);
        assertThat(history.statusCode()).isEqualTo(200);
        assertThat(history.body()).contains("REVIEW_REQUESTED", "REVIEW_RESOLVED", "HTTP_503", "서비스 운영자");
        assertThat(operator.postWithKey(runPath + "/retry", UUID.randomUUID().toString(), opsCsrf, null).statusCode()).isEqualTo(202);
        jdbc.update("UPDATE notice_delivery_attempts SET status = 'ACCEPTED', finished_at = CURRENT_TIMESTAMP WHERE id = ?", notice);
        assertError(operator.postWithKey(runPath + "/retry", UUID.randomUUID().toString(), opsCsrf, null), 409, "DELIVERY_NOT_RETRYABLE");

        UUID revoked = failNoticeDelivery(leader, leadCsrf, meeting);
        String membership = ownMembershipId(member, team);
        assertThat(leader.write(team + "/members/" + membership, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(operator.postWithKey(ops + "/deliveries/" + revoked + "/retry", UUID.randomUUID().toString(), opsCsrf, null),
                409, "DELIVERY_NOT_RETRYABLE");
        var answered = operator.postWithKey(ops + "/replies", UUID.randomUUID().toString(), opsCsrf,
                "{\"body\":\"공급자 접수를 확인했어요.\",\"close\":true}");
        assertThat(answered.statusCode()).isEqualTo(200);
        assertThat(json.readTree(answered.body()).path("status").asString()).isEqualTo("CLOSED");
        assertThat(member.get(customerPath).body()).contains("공급자 접수를 확인했어요.");
        assertThat(jdbc.queryForList("SELECT kind FROM operator_audit_events WHERE ticket_id = ?", String.class, ticket))
                .contains("TICKET_VIEWED", "TIMELINE_VIEWED", "DELIVERY_REQUEUED", "CLOSED");
        assertThat(jdbc.queryForList("SELECT status FROM delivery_status_events WHERE delivery_id = ? ORDER BY id",
                String.class, reminder)).containsSubsequence("PENDING", "FAILED", "PENDING");
        var empty = json.readTree(operator.get("/api/operator/overview").body()).path("unanswered");
        assertThat(empty.path("count").asLong()).isZero();
        assertThat(empty.has("oldestId")).isFalse();
        jdbc.update("UPDATE operator_roles SET revoked_at = CURRENT_TIMESTAMP WHERE account_id = ? AND team_id = ?", account, teamId);
        assertError(operator.get("/api/operator/overview"), 403, "FORBIDDEN");
        assertError(operator.get(ops), 403, "FORBIDDEN");
    }

    @Test
    void appliesTeamEntitlementsAcrossListsAndDirectRoutesAndAggregatesOnlyAgreedUsage() throws Exception {
        var leader = signIn("plans-leader", "이용 범위 팀장");
        var member = signIn("plans-member", "이용 범위 멤버");
        var operator = signIn("plans-operator", "이용 범위 운영자");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String opsCsrf = csrfToken(operator);
        String team = createTeamPath(leader, leadCsrf);
        String other = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        assertThat(member.acceptInvitation(issue(leader, other + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        UUID teamId = pathId(team);
        UUID account = UUID.fromString(json.readTree(operator.get("/api/me").body()).path("id").asString());
        jdbc.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", account, teamId);
        String config = "/api/operator/teams/" + teamId + "/entitlement";
        String foreign = "/api/operator/teams/" + pathId(other) + "/entitlement";
        var pilot = json.createObjectNode().put("plan", "PAID").putNull("validUntil").putNull("historyDepth")
                .put("searchEnabled", true).put("versionHistoryEnabled", true).put("auditHistoryEnabled", true)
                .put("metricsEnabled", true);
        assertError(leader.write(config, "PUT", leadCsrf, pilot.toString()), 403, "FORBIDDEN");
        assertError(operator.write(foreign, "PUT", opsCsrf, pilot.toString()), 404, "NOT_FOUND");
        assertThat(json.readTree(operator.get("/api/operator/entitlements").body()).path("items")).hasSize(1);
        assertThat(operator.write(config, "PUT", opsCsrf, pilot.toString()).statusCode()).isEqualTo(200);
        assertThat(operator.write(config, "PUT", opsCsrf, pilot.toString()).statusCode()).isEqualTo(200);
        assertThat(json.readTree(leader.get(team + "/entitlement").body()).path("plan").asString()).isEqualTo("PAID");
        assertThat(json.readTree(leader.get(other + "/entitlement").body()).path("metricsEnabled").asBoolean()).isFalse();
        assertThat(json.readTree(leader.get(team + "/audit").body()).path("items")).hasSize(1);
        assertError(member.get(team + "/audit"), 403, "FORBIDDEN");

        var template = leader.postWithKey(team + "/templates", UUID.randomUUID().toString(), leadCsrf,
                "{\"title\":\"공용 양식\",\"kind\":\"REFLECTION\",\"body\":\"첫 양식\"}");
        assertThat(template.statusCode()).isEqualTo(201);
        var firstTemplate = json.readTree(template.body());
        String versions = team + "/templates/" + firstTemplate.path("id").asString() + "/versions";
        String v1 = versions + "/" + firstTemplate.path("latestVersionId").asString();
        var secondTemplate = leader.postWithKey(versions, UUID.randomUUID().toString(), leadCsrf,
                "{\"title\":\"공용 양식\",\"body\":\"최신 양식\",\"expectedVersion\":1}");
        assertThat(secondTemplate.statusCode()).isEqualTo(201);
        assertThat(member.get(v1).statusCode()).isEqualTo(200);
        assertThat(member.get(other + "/history").statusCode()).isEqualTo(200);

        String oldest = createMeetingPath(leader, leadCsrf, team, withPreparations("""
                {"title":"담는 준비","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var material = registerMaterial(leader, leadCsrf, oldest, TEMPLATE_MATERIAL);
        String materialUrl = team + "/materials/" + material.path("id").asString() + "/open";
        var prep = json.readTree(member.get(oldest).body()).path("preparations").get(0);
        String capture = capturePath(oldest, prep);
        assertThat(member.write(capture, "POST", memberCsrf, null).statusCode()).isEqualTo(201);
        assertThat(member.write(capture, "POST", memberCsrf, null).statusCode()).isEqualTo(200);
        String events = "/api/usage/events";
        var source = json.createObjectNode().put("eventId", UUID.randomUUID().toString()).put("kind", "SOURCE_OPENED")
                .put("teamId", teamId.toString()).put("meetingId", pathId(oldest).toString());
        var revisit = json.createObjectNode().put("eventId", UUID.randomUUID().toString()).put("kind", "TODAY_OPENED")
                .putNull("teamId").putNull("meetingId");
        for (var event : List.of(source, revisit)) {
            assertThat(member.write(events, "POST", memberCsrf, event.toString()).statusCode()).isEqualTo(204);
            assertThat(member.write(events, "POST", memberCsrf, event.toString()).statusCode()).isEqualTo(204);
        }
        for (String field : List.of("memo", "rawUrl", "chatBody")) {
            assertError(member.write(events, "POST", memberCsrf, source.deepCopy().put(field, "private").toString()),
                    400, "VALIDATION_FAILED");
        }
        assertError(operator.write(events, "POST", opsCsrf, source.toString()), 404, "NOT_FOUND");
        String current = oldest;
        Instant start = clock.instant();
        for (int i = 0; i < 4; i++) {
            when(clock.instant()).thenReturn(start.plusSeconds(i + 1));
            String key = UUID.randomUUID().toString();
            var reuse = i == 1 ? List.of(registerMaterial(leader, leadCsrf, current, TEMPLATE_MATERIAL).path("id").asString())
                    : List.<String>of();
            String body = finalizationWrite(1, "회차 마무리 " + (i + 1), reuse, "");
            var result = leader.postWithKey(current + "/finalize", key, leadCsrf, body);
            assertThat(result.statusCode()).isEqualTo(201);
            assertThat(leader.postWithKey(current + "/finalize", key, leadCsrf, body).statusCode()).isEqualTo(200);
            current = team + "/meetings/" + json.readTree(result.body()).path("nextMeeting").path("id").asString();
        }
        assertThat(json.readTree(member.get(team + "/meetings").body()).path("recent")).hasSize(4);
        var file = leader.upload("/api/files", UUID.randomUUID().toString(), leadCsrf, "plan.txt",
                "첫 파일".getBytes(StandardCharsets.UTF_8), pathId(current).toString(), "ATTACHMENT");
        assertThat(file.statusCode()).isEqualTo(201);
        String v1File = "/api/files/" + json.readTree(file.body()).path("id").asString();
        var replacement = leader.upload(v1File + "/versions", UUID.randomUUID().toString(), leadCsrf, "plan.txt",
                "최신 파일".getBytes(StandardCharsets.UTF_8), pathId(current).toString(), "ATTACHMENT");
        assertThat(replacement.statusCode()).isEqualTo(201);
        String v2File = "/api/files/" + json.readTree(replacement.body()).path("id").asString();
        assertThat(member.get(v1File + "/content").statusCode()).isEqualTo(200);
        var audit = json.readTree(leader.get(team + "/audit").body()).path("items");
        assertThat(audit).hasSize(5);
        String auditId = audit.get(0).path("id").asString();
        assertThat(leader.get(team + "/audit/" + auditId).body()).contains("MEETING_FINALIZED");

        var expired = pilot.deepCopy().put("validUntil", "2000-01-01T00:00:00Z");
        assertThat(operator.write(config, "PUT", opsCsrf, expired.toString()).statusCode()).isEqualTo(200);
        var fallback = json.readTree(leader.get(team + "/entitlement").body());
        assertThat(fallback.path("plan").asString()).isEqualTo("FREE");
        assertThat(fallback.path("expired").asBoolean()).isTrue();
        assertThat(fallback.path("historyDepth").asInt()).isEqualTo(3);
        assertThat(json.readTree(member.get(team + "/meetings").body()).path("recent")).hasSize(3);
        assertError(member.get(oldest), 404, "NOT_FOUND");
        assertError(member.get(materialUrl), 404, "NOT_FOUND");
        assertThat(member.get(current).statusCode()).isEqualTo(200);
        assertError(member.get(team + "/history"), 403, "ENTITLEMENT_REQUIRED");
        assertError(member.get(v1), 404, "NOT_FOUND");
        assertThat(json.readTree(member.get(versions).body()).path("items")).hasSize(1);
        assertError(member.get(v1File + "/content"), 404, "NOT_FOUND");
        assertThat(member.get(v2File + "/content").body()).isEqualTo("최신 파일");
        assertError(leader.get(team + "/audit"), 403, "ENTITLEMENT_REQUIRED");
        assertError(leader.get(team + "/audit/" + auditId), 403, "ENTITLEMENT_REQUIRED");
        assertThat(member.get(other + "/history").statusCode()).isEqualTo(200);
        assertThat(json.readTree(leader.get(other + "/entitlement").body()).path("expired").asBoolean()).isFalse();

        assertThat(member.write(events, "POST", memberCsrf, revisit.put("eventId", UUID.randomUUID().toString())
                .toString()).statusCode()).isEqualTo(204);
        assertError(operator.get("/api/operator/usage?teamId=" + pathId(other)), 404, "NOT_FOUND");
        assertError(leader.get("/api/operator/usage"), 403, "FORBIDDEN");
        var report = operator.get("/api/operator/usage?teamId=" + teamId);
        assertPrivateNoStore(report);
        var counts = new java.util.HashMap<String, Integer>();
        json.readTree(report.body()).path("items").forEach(metric -> counts.put(metric.path("metric").asString(),
                metric.path("count").asInt()));
        assertThat(counts).containsExactlyInAnyOrderEntriesOf(java.util.Map.of(
                "MEETING_FINALIZED", 4, "SOURCE_OPENED", 1, "PREPARATION_CAPTURED", 1, "TODAY_OPENED", 1, "MATERIAL_REUSED", 1));
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name = 'team_usage_events'",
                String.class)).containsExactlyInAnyOrder("team_id", "kind", "event_id", "event_date");
        assertThat(jdbc.queryForList("SELECT event_id FROM team_usage_events WHERE team_id = ?", UUID.class, pathId(other))).isEmpty();

        var free = pilot.deepCopy().put("plan", "FREE").put("historyDepth", 0).put("metricsEnabled", false);
        assertThat(operator.write(config, "PUT", opsCsrf, free.toString()).statusCode()).isEqualTo(200);
        assertThat(leader.write(current + "/cancel", "POST", leadCsrf, versionWrite(1)).statusCode()).isEqualTo(200);
        assertThat(json.readTree(member.get(team + "/meetings").body()).path("recent")).isEmpty();
        assertError(member.get(current), 404, "NOT_FOUND");
    }

    @Test
    void protectsDataArchivesAndReappliesErasureAndLinkRevocationAfterRestoringABackup() throws Exception {
        var owner = signIn("data-owner", "삭제 검증 계정");
        var sameAccount = signIn("data-owner", "삭제 검증 계정");
        var successor = signIn("data-successor", "새 팀장");
        var outside = signIn("data-outsider", "외부 계정");
        UUID ownerId = accountId(owner);
        String csrf = csrfToken(owner);
        String successorCsrf = csrfToken(successor);
        String team = createTeamPath(owner, csrf);
        String memberId = json.readTree(successor.acceptInvitation(issue(owner, team + "/invitations", csrf).token(),
                successorCsrf).body()).path("id").asString();
        assertThat(memberId).isEqualTo(pathId(team).toString());
        String meeting = createMeetingPath(owner, csrf, team, UNSCHEDULED_MEETING);
        String meetingId = pathId(meeting).toString();
        String mine = uploadDataFixture(owner, csrf, "my-private.txt", "private bytes", null);
        String teamFile = uploadDataFixture(owner, csrf, "my-team.txt", "shared bytes", meetingId);
        String otherTeamFile = uploadDataFixture(successor, successorCsrf, "other-team.txt", "other team bytes", meetingId);
        String theirPrivate = uploadDataFixture(successor, successorCsrf, "other-private.txt", "other private bytes", null);
        jdbc.update("""
                INSERT INTO study_goals VALUES (?,1,171,CURRENT_DATE,'{}'),(?,1,254,CURRENT_DATE,'{}')
                """, ownerId, accountId(successor));
        assertThat(successor.get("/api/files/" + teamFile + "/content").statusCode()).isEqualTo(200);
        assertError(successor.get("/api/files/" + mine + "/content"), 404, "NOT_FOUND");
        assertError(owner.get("/api/files/" + theirPrivate + "/content"), 404, "NOT_FOUND");
        String requestPath = "/api/me/data-requests";
        String exportKey = UUID.randomUUID().toString();
        var export = owner.postWithKey(requestPath, exportKey, csrf, "{\"kind\":\"EXPORT\"}");
        assertThat(export.statusCode()).isEqualTo(202);
        var issued = json.readTree(export.body());
        String item = requestPath + "/" + issued.path("id").asString();
        assertThat(json.readTree(owner.postWithKey(requestPath, exportKey, csrf, "{\"kind\":\"EXPORT\"}").body())).isEqualTo(issued);
        assertError(owner.postWithKey(requestPath, exportKey, csrf, "{\"kind\":\"DELETE\"}"), 409, "IDEMPOTENCY_KEY_REUSED");
        assertError(outside.get(item), 404, "NOT_FOUND");
        assertError(successor.get(item + "/download"), 404, "NOT_FOUND");
        assertError(new Browser().get(item + "/download"), 401, "AUTH_REQUIRED");
        var archive = owner.client.send(HttpRequest.newBuilder(app(item + "/download")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(archive.statusCode()).isEqualTo(200);
        assertPrivateNoStore(archive);
        assertThat(archive.headers().firstValue("content-type")).contains("application/zip");
        var entries = new java.util.HashMap<String, String>();
        try (var stream = new ZipInputStream(new java.io.ByteArrayInputStream(archive.body()))) {
            for (var entry = stream.getNextEntry(); entry != null; entry = stream.getNextEntry()) {
                entries.put(entry.getName(), new String(stream.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        assertThat(entries).containsEntry("files/" + mine + ".bin", "private bytes")
                .containsEntry("files/" + teamFile + ".bin", "shared bytes")
                .doesNotContainKeys("files/" + theirPrivate + ".bin", "files/" + otherTeamFile + ".bin");
        assertThat(entries.get("profile.json")).contains("삭제 검증 계정").doesNotContain("data-owner", "oidc_subject", "oidc_issuer");
        var goals = json.readTree(entries.get("study-goals.json"));
        assertThat(goals).hasSize(1);
        assertThat(goals.get(0).get("daily").asInt()).isEqualTo(171);

        var savedTime = clock.instant();
        when(clock.instant()).thenReturn(Instant.parse(issued.path("downloadExpiresAt").asString()));
        assertThat(json.readTree(owner.get(item).body()).path("status").asString()).isEqualTo("EXPIRED");
        assertError(owner.get(item + "/download"), 404, "NOT_FOUND");
        when(clock.instant()).thenReturn(savedTime);

        var deletion = owner.postWithKey(requestPath, UUID.randomUUID().toString(), csrf, "{\"kind\":\"DELETE\"}");
        assertThat(deletion.statusCode()).isEqualTo(202);
        String removal = requestPath + "/" + json.readTree(deletion.body()).path("id").asString();
        assertThat(json.readTree(deletion.body()).path("status").asString()).isEqualTo("BLOCKED");
        assertThat(json.readTree(deletion.body()).path("blockingTeams").get(0).path("teamId").asString()).isEqualTo(pathId(team).toString());
        assertThat(json.readTree(owner.write(removal + "/confirm", "POST", csrf, null).body()).path("status").asString())
                .isEqualTo("BLOCKED");
        assertError(successor.write(removal + "/confirm", "POST", successorCsrf, null), 404, "NOT_FOUND");
        registerPush(owner, csrf, pushBody("https://push.example.test/delete-account-recovery"));
        jdbc.update("INSERT INTO personal_events (id, owner_id, title, starts_at, memo) VALUES (?, ?, ?, now(), ?)",
                UUID.randomUUID(), ownerId, "삭제할 개인 일정", "private note");

        UUID survivor = accountId(successor);
        var survivorExport = successor.postWithKey(requestPath, UUID.randomUUID().toString(), successorCsrf, "{\"kind\":\"EXPORT\"}");
        UUID revocationId = pathId(requestPath + "/" + json.readTree(survivorExport.body()).path("id").asString());
        String revoke = requestPath + "/" + revocationId + "/download";
        String database = POSTGRES.getDatabaseName();
        String restored = "shareroom_data_restore";
        String user = POSTGRES.getUsername();
        // This team's successor joins after the backup. Recovery must erase the account without inventing a new leader.
        String laterTeam = createTeamPath(owner, csrf);
        // An existing leaderless team unrelated to this deletion is outside the recovery result.
        jdbc.update("INSERT INTO teams (id, name) VALUES (?, ?)", UUID.randomUUID(), "복구 대상이 아닌 기록");
        String previousOwnerSession = owner.sessionCookie();
        com.oneul.shareroom.RecoveryDrill.mark("restore last included team write committed");
        postgres("pg_dump", "-U", user, "-Fc", "-f", "/tmp/shareroom-data-before.dump", database);
        String afterSnapshot = com.oneul.shareroom.RecoveryDrill.enabled() ? createTeamPath(successor, successorCsrf) : null;
        com.oneul.shareroom.RecoveryDrill.mark("restore dump complete and later team write committed");

        assertThat(successor.acceptInvitation(issue(owner, laterTeam + "/invitations", csrf).token(),
                successorCsrf).statusCode()).isEqualTo(200);
        for (String handedOff : List.of(team, laterTeam)) {
            var transfer = owner.postWithKey(handedOff + "/leadership/transfer", UUID.randomUUID().toString(), csrf,
                    json.createObjectNode().put("membershipId", ownMembershipId(successor, handedOff)).toString());
            assertThat(transfer.statusCode()).isEqualTo(200);
        }
        assertThat(json.readTree(owner.get(removal).body()).path("status").asString()).isEqualTo("PENDING");
        assertThat(successor.write(revoke, "DELETE", successorCsrf, null).statusCode()).isEqualTo(204);
        assertThat(successor.write(revoke, "DELETE", successorCsrf, null).statusCode()).isEqualTo(204);
        assertError(successor.get(revoke), 404, "NOT_FOUND");
        assertError(owner.write(removal + "/confirm", "POST", null, null), 403, "CSRF_INVALID");
        var completed = owner.write(removal + "/confirm", "POST", csrf, null);
        assertThat(completed.statusCode()).as(completed.body()).isEqualTo(200);
        assertThat(json.readTree(completed.body()).path("status").asString()).isEqualTo("COMPLETED");
        assertError(owner.get(meeting), 401, "AUTH_REQUIRED");
        assertError(sameAccount.get(item + "/download"), 401, "AUTH_REQUIRED");
        assertThat(successor.get("/api/files/" + teamFile + "/content").body()).isEqualTo("shared bytes");
        var revision = successor.upload("/api/files/" + teamFile + "/versions", UUID.randomUUID().toString(),
                successorCsrf, "my-team-v2.txt", "edited team bytes".getBytes(StandardCharsets.UTF_8), meetingId, "ATTACHMENT");
        assertThat(revision.statusCode()).as(revision.body()).isEqualTo(201);
        assertThat(successor.get("/api/files/" + json.readTree(revision.body()).path("id").asString() + "/content").body())
                .isEqualTo("edited team bytes");
        assertThat(successor.get("/api/files/" + theirPrivate + "/content").body()).isEqualTo("other private bytes");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name = ?", Integer.class, ownerId.toString())).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM personal_events WHERE owner_id = ?", Integer.class, ownerId)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM push_subscriptions WHERE account_id = ? AND endpoint <> ''",
                Integer.class, ownerId)).isZero();
        assertThat(jdbc.queryForList("SELECT state FROM data_request_events WHERE request_id = ? ORDER BY id",
                String.class, pathId(removal))).containsExactly("BLOCKED", "COMPLETED");

        var returnAttempt = new Browser();
        var auth = URI.create(returnAttempt.get("/oauth2/authorization/google").headers().firstValue("location").orElseThrow());
        var code = provider.issueCode("data-owner", "삭제 검증 계정", formValue(auth.getRawQuery(), "nonce"));
        assertThat(returnAttempt.get("/login/oauth2/code/google?code=" + code + "&state="
                + formValue(auth.getRawQuery(), "state")).headers().firstValue("location"))
                .hasValueSatisfying(value -> assertThat(value).endsWith("/?login=failed"));
        assertError(returnAttempt.get("/api/me"), 401, "AUTH_REQUIRED");

        postgres("pg_dump", "-U", user, "--data-only", "--inserts", "--on-conflict-do-nothing",
                "--table=account_deletion_ledger", "--table=data_export_revocations",
                "-f", "/tmp/shareroom-data-ledgers.sql", database);
        postgres("createdb", "-U", user, restored);
        postgres("pg_restore", "-U", user, "--exit-on-error", "-d", restored, "/tmp/shareroom-data-before.dump");
        assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc",
                "SELECT deleted_at IS NULL FROM accounts WHERE id = '" + ownerId + "'")).isEqualTo("t");
        assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc",
                "SELECT daily FROM study_goals WHERE account_id = '" + ownerId + "'")).isEqualTo("171");
        postgres("psql", "-U", user, "-d", restored, "-v", "ON_ERROR_STOP=1", "-f", "/tmp/shareroom-data-ledgers.sql");
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(postgres("psql", "-U", user, "-d", restored, "-v", "ON_ERROR_STOP=1", "-Atqc",
                    "SELECT * FROM replay_account_deletions()")).isEqualTo(pathId(laterTeam).toString());
        }
        assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc", """
                SELECT account_id FROM memberships WHERE team_id = '%s' AND role = 'LEADER' AND revoked_at IS NULL
                """.formatted(pathId(team)))).isEqualTo(survivor.toString());
        assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc", """
                SELECT daily FROM study_goals WHERE account_id IN ('%s','%s')
                """.formatted(ownerId, survivor))).isEqualTo("254");
        assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc", """
                SELECT a.deleted_at IS NOT NULL,
                    NOT EXISTS (SELECT 1 FROM spring_session WHERE principal_name = a.id::text),
                    NOT EXISTS (SELECT 1 FROM file_assets WHERE owner_id = a.id AND team_id IS NULL),
                    NOT EXISTS (SELECT 1 FROM push_subscriptions WHERE account_id = a.id AND revoked_at IS NULL),
                    EXISTS (SELECT 1 FROM file_assets WHERE id = '%s' AND owner_id = a.id AND revoked_at IS NULL),
                    EXISTS (SELECT 1 FROM data_requests d JOIN data_export_revocations r ON r.request_id = d.id
                        WHERE d.id = '%s' AND d.account_id = '%s'),
                    EXISTS (SELECT 1 FROM data_requests d WHERE d.id = '%s' AND d.status = 'COMPLETED')
                FROM accounts a WHERE a.id = '%s'
                """.formatted(teamFile, revocationId, survivor, pathId(removal), ownerId))).isEqualTo("t|t|t|t|t|t|t");
        if (afterSnapshot != null) {
            assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc",
                    "SELECT count(*) FROM teams WHERE id='" + pathId(afterSnapshot) + "'")).isEqualTo("0");
            assertThat(postgres("psql", "-U", user, "-d", restored, "-Atqc",
                    "SELECT count(*) FROM teams WHERE id='" + pathId(laterTeam) + "'")).isEqualTo("1");
            com.oneul.shareroom.RecoveryDrill.mark("restore pre-dump write present post-dump write absent and ledgers reapplied");
            var url = POSTGRES.getJdbcUrl().replace("/" + database, "/" + restored);
            try (var server = new org.springframework.boot.builder.SpringApplicationBuilder(
                    com.oneul.shareroom.ShareroomApplication.class, ProviderConfiguration.class)
                    .run("--server.port=0","--google.client.id=false","--spring.datasource.url="+url,
                            "--spring.datasource.username="+user,"--spring.datasource.password="+POSTGRES.getPassword(),
                            "--shareroom.push.worker.enabled=false","--shareroom.notices.scheduler.enabled=false")) {
                int restoredPort = ((org.springframework.boot.web.server.context.WebServerApplicationContext)server).getWebServer().getPort();
                var target = URI.create("http://localhost:"+restoredPort+"/api/teams");
                try (HttpClient restoredClient = HttpClient.newHttpClient()) {
                    for (String path : List.of("/api/me", item + "/download")) {
                        var denied = HttpRequest.newBuilder(target.resolve(path))
                                .header("Cookie", "SESSION=" + previousOwnerSession).build();
                        assertError(restoredClient.send(denied, HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
                    }
                }
                var retainedFile = HttpRequest.newBuilder(target.resolve("/api/files/" + teamFile + "/content")).build();
                var content = successor.client.send(retainedFile, HttpResponse.BodyHandlers.ofString());
                assertThat(content.statusCode()).isEqualTo(200);
                assertThat(content.body()).isEqualTo("shared bytes");
                var revokedDownload = HttpRequest.newBuilder(target.resolve(revoke)).build();
                assertThat(successor.client.send(revokedDownload, HttpResponse.BodyHandlers.discarding()).statusCode())
                        .isEqualTo(404);
                com.oneul.shareroom.RecoveryDrill.mark("restore old session and export HTTP 401, team bytes HTTP 200 and revoked download HTTP 404");
                var request = HttpRequest.newBuilder(target).header("Content-Type","application/json")
                        .header("X-CSRF-TOKEN",successorCsrf).header("Idempotency-Key",UUID.randomUUID().toString())
                        .POST(HttpRequest.BodyPublishers.ofString("{\"name\":\"복구 뒤 첫 저장\"}")).build();
                var saved = successor.client.send(request,HttpResponse.BodyHandlers.ofString());
                assertThat(saved.statusCode()).as(saved.body()).isEqualTo(201);
                com.oneul.shareroom.RecoveryDrill.mark("restore survivor authenticated write HTTP 201");
            }
        }
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="SHAREROOM_RECOVERY_DRILL",matches="1")
    void seesQueuedPushOnTheScopedOperatorDashboard() throws Exception {
        var leader=signIn("drill-notice","복구 팀장");
        var operator=signIn("drill-operator","복구 담당자");
        String csrf=csrfToken(leader);
        String team=createTeamPath(leader,csrf);
        String room=createMeetingPath(leader,csrf,team,UNSCHEDULED_MEETING);
        jdbc.update("INSERT INTO operator_roles(account_id,team_id) VALUES (?,?)",accountId(operator),pathId(team));
        registerPush(leader,csrf,pushBody("https://push.example.test/drill-backlog"));
        var issued=leader.postWithKey(room+"/notices",UUID.randomUUID().toString(),csrf,
                "{\"title\":\"drill\",\"body\":\"queued\",\"audience\":\"TEAM\",\"membershipIds\":[],\"deliverAt\":null,\"sourceMessageId\":null}");
        assertThat(issued.statusCode()).isEqualTo(202);
        com.oneul.shareroom.RecoveryDrill.mark("push user notice accepted HTTP 202 while delivery paused");
        var list=operator.get("/api/operator/runs?status=QUEUED");
        assertThat(list.statusCode()).isEqualTo(200);
        UUID dispatch=UUID.fromString(json.readTree(issued.body()).path("id").asString());
        UUID runId=jdbc.queryForObject("""
                SELECT a.id FROM notice_delivery_attempts a JOIN notice_recipients r ON r.id=a.recipient_id
                WHERE r.dispatch_id=?
                """,UUID.class,dispatch);
        assertThat(json.readTree(list.body()).path("items")).anySatisfy(row ->
                assertThat(row.path("id").asString()).isEqualTo(runId.toString()));
        com.oneul.shareroom.RecoveryDrill.mark("push queued delivery visible on operator runs");
    }

    private String uploadDataFixture(Browser owner, String csrf, String name, String content, String meetingId) throws Exception {
        var file = owner.upload("/api/files", UUID.randomUUID().toString(), csrf, name,
                content.getBytes(StandardCharsets.UTF_8), meetingId, "ATTACHMENT");
        assertThat(file.statusCode()).as(file.body()).isEqualTo(201);
        return json.readTree(file.body()).path("id").asString();
    }

    private static String postgres(String... command) throws Exception {
        var result = POSTGRES.execInContainer(command);
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        return result.getStdout().strip();
    }

    private UUID failNoticeDelivery(Browser leader, String csrf, String meeting) throws Exception {
        var sent = leader.postWithKey(meeting + "/notices", UUID.randomUUID().toString(), csrf, """
                {"title":"문의에 연결한 공지","body":"자료를 확인해 주세요","audience":"TEAM",
                 "membershipIds":[],"deliverAt":null,"sourceMessageId":null}
                """);
        assertThat(sent.statusCode()).isEqualTo(202);
        UUID dispatch = UUID.fromString(json.readTree(sent.body()).path("id").asString());
        return jdbc.queryForObject("""
                UPDATE notice_delivery_attempts a SET status = 'FAILED', attempt_count = 1, attempted_at = CURRENT_TIMESTAMP,
                    finished_at = CURRENT_TIMESTAMP, error_code = 'HTTP_503'
                FROM notice_recipients r WHERE r.id = a.recipient_id AND r.dispatch_id = ? RETURNING a.id
                """, UUID.class, dispatch);
    }

    private static UUID pathId(String path) {
        return UUID.fromString(path.substring(path.lastIndexOf('/') + 1));
    }

    @Test
    void promotesOnlyScopedTicketsAndLeavesPrivateTextOutOfIncidentRecords() throws Exception {
        var writer = signIn("incident-writer", "문의 작성자");
        var teamOperator = signIn("incident-support", "문의 운영자");
        var incidentOperator = signIn("incident-manager", "장애 운영자");
        String writerCsrf = csrfToken(writer);
        String supportCsrf = csrfToken(teamOperator);
        String managerCsrf = csrfToken(incidentOperator);
        String team = createTeamPath(writer, writerCsrf);
        UUID ticketScope = pathId(team);
        UUID teamOperatorId = UUID.fromString(json.readTree(teamOperator.get("/api/me").body()).path("id").asString());
        UUID incidentOperatorId = UUID.fromString(json.readTree(incidentOperator.get("/api/me").body()).path("id").asString());
        jdbc.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", teamOperatorId, ticketScope);
        jdbc.update("INSERT INTO incident_operators (account_id) VALUES (?)", incidentOperatorId);
        UUID unrelatedTeam = pathId(createTeamPath(writer, writerCsrf));
        String ownTicket = incidentTicket(writer, writerCsrf, ticketScope);
        String foreignTicket = incidentTicket(writer, writerCsrf, unrelatedTeam);
        String classification = "{\"kind\":\"REQUEST_FAILURE\",\"component\":\"MEETING\",\"impact\":\"SINGLE_CASE\"}";
        assertError(writer.write(ownTicket, "POST", writerCsrf, classification), 403, "FORBIDDEN");
        assertError(incidentOperator.get(ownTicket), 403, "FORBIDDEN");
        assertError(teamOperator.write(foreignTicket, "POST", supportCsrf, classification), 404, "NOT_FOUND");
        assertError(teamOperator.write(ownTicket, "POST", supportCsrf,
                ((ObjectNode) json.readTree(classification)).put("body", "임의 원문").toString()), 400, "VALIDATION_FAILED");
        var promoted = teamOperator.write(ownTicket, "POST", supportCsrf, classification);
        assertThat(promoted.statusCode()).isEqualTo(202);
        var result = json.readTree(promoted.body()).path("incident");
        assertThat(result.path("state").asString()).isEqualTo("READY");
        assertThat(promoted.body()).doesNotContain("문의 작성자", "외부로 나가면 안 되는 원문", ticketScope.toString(), teamOperatorId.toString());
        assertThat(json.readTree(teamOperator.write(ownTicket, "POST", supportCsrf, classification).body()).path("incident"))
                .isEqualTo(result);
        String detail = "/api/operator/incidents/" + result.path("id").asString();
        assertError(teamOperator.get(detail), 403, "FORBIDDEN");
        var history = incidentOperator.get(detail);
        assertPrivateNoStore(history);
        assertThat(history.body()).contains("TICKET_PROMOTED").doesNotContain("외부로 나가면 안 되는 원문");
        assertThat(json.readTree(incidentOperator.get("/api/operator/incidents").body()).path("items")).hasSize(1);
        var overview = json.readTree(incidentOperator.get("/api/operator/overview").body());
        assertThat(overview.has("unanswered")).isFalse();
        assertThat(overview.has("failedDeliveries")).isFalse();
        assertThat(overview.has("ai")).isFalse();
        long openCount = overview.at("/activeIncidents/count").asLong();
        assertThat(openCount).isPositive();
        var recovered = incidentOperator.write(detail + "/recovered", "PUT", managerCsrf, null);
        var after = json.readTree(incidentOperator.get("/api/operator/overview").body());
        assertThat(after.at("/activeIncidents/count").asLong()).isEqualTo(openCount - 1);
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(json.readTree(recovered.body()).path("recoveredAt").isString()).isTrue();
    }

    @Test
    void limitsOverviewToAiReadersAndSeparatesFailuresFromTheDailyLimit() throws Exception {
        var reader = signIn("overview-ai-reader", "AI 통계 운영자");
        UUID viewer = accountId(reader);
        String overview = "/api/operator/overview";
        assertError(reader.get(overview), 403, "FORBIDDEN");
        try (var anonymous = HttpClient.newHttpClient()) {
            assertError(anonymous.send(HttpRequest.newBuilder(app(overview)).GET().build(),
                    HttpResponse.BodyHandlers.ofString()), 401, "AUTH_REQUIRED");
        }
        jdbc.update("INSERT INTO ai_usage_readers (account_id) VALUES (?)", viewer);
        var previous = json.readTree(reader.get(overview).body()).path("ai");
        var failed = UUID.randomUUID();
        var limited = UUID.randomUUID();
        try {
            jdbc.update("""
                    INSERT INTO ai_jobs(id, owner_id, kind, status, error_code)
                    VALUES (?, ?, 'PERSONAL_TEXT', 'FAILED', 'PROVIDER_FAILED'),
                           (?, ?, 'PERSONAL_TEXT', 'FAILED', 'DAILY_API_LIMIT')
                    """, failed, viewer, limited, viewer);
            var response = reader.get(overview);
            assertThat(response.statusCode()).isEqualTo(200);
            assertPrivateNoStore(response);
            var report = json.readTree(response.body());
            assertThat(report.has("unanswered")).isFalse();
            assertThat(report.has("automation")).isFalse();
            assertThat(report.has("traffic")).isFalse();
            assertThat(report.has("failedDeliveries")).isFalse();
            assertThat(report.has("activeIncidents")).isFalse();
            assertThat(report.at("/ai/failed").asLong()).isEqualTo(previous.path("failed").asLong() + 1);
            assertThat(report.at("/ai/limited").asLong()).isEqualTo(previous.path("limited").asLong() + 1);
            assertThat(report.at("/ai/costStatus").asString()).isEqualTo("NOT_CONNECTED");
            assertThat(report.at("/ai/usageSource").asString()).isEqualTo("INTERNAL_CALL_LEDGER");
            assertThat(response.body()).doesNotContain(failed.toString(), limited.toString());
            assertThat(reader.get("/api/operator/ai-usage").statusCode()).isEqualTo(200);
            assertError(reader.get("/api/operator/runs"), 403, "FORBIDDEN");
            assertError(reader.get("/api/operator/incidents"), 403, "FORBIDDEN");
        } finally {
            jdbc.update("DELETE FROM ai_jobs WHERE id IN (?, ?)", failed, limited);
            jdbc.update("DELETE FROM ai_usage_readers WHERE account_id = ?", viewer);
        }
        assertError(reader.get(overview), 403, "FORBIDDEN");
    }

    private String incidentTicket(Browser writer, String csrf, UUID team) throws Exception {
        var body = json.createObjectNode().put("teamId", team.toString()).putNull("meetingId").put("category", "OTHER")
                .put("title", "외부로 나가면 안 되는 원문").put("body", "원본 비공개 메모");
        var saved = writer.postWithKey("/api/support/tickets", UUID.randomUUID().toString(), csrf, body.toString());
        assertThat(saved.statusCode()).isEqualTo(201);
        return "/api/operator/tickets/" + json.readTree(saved.body()).path("id").asString() + "/incident";
    }

    @Test
    void editsAndRevokesCapturedPreparationWithoutRewritingPersonalProgress() throws Exception {
        var leader = signIn("coordination-preparation-leader", "팀장");
        var member = signIn("coordination-preparation-member", "팀원");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String path = createMeetingPath(leader, leadCsrf, team, withPreparations("""
                {"title":"자료 읽기","assigneeMembershipId":null,"dueKind":"MEETING_START","fixedDueAt":null}
                """));
        var preparation = json.readTree(leader.get(path).body()).get("preparations").get(0);
        String prepare = path + "/preparations/" + preparation.get("id").asString();
        var captured = capturePreparation(member, memberCsrf, path, preparation, 201);
        String taskPath = "/api/today/tasks/" + captured.get("id").asString();
        String progress = "{\"expectedVersion\":1,\"isCompleted\":true,\"memo\":\"개인 메모\"}";
        var completed = member.write(taskPath, "PATCH", memberCsrf, progress);
        assertThat(completed.statusCode()).isEqualTo(200);
        var edit = json.createObjectNode().put("expectedVersion", 1).put("title", "지정 준비")
                .put("assigneeMembershipId", membershipId(leader, team, 0)).put("dueKind", "FIXED")
                .put("fixedDueAt", "2030-01-03T00:00:00Z");
        assertError(member.write(prepare, "PUT", memberCsrf, edit.toString()), 403, "FORBIDDEN");
        assertThat(leader.write(prepare, "PUT", leadCsrf, edit.toString()).statusCode()).isEqualTo(200);
        assertError(leader.write(prepare, "PUT", leadCsrf, edit.toString()), 409, "VERSION_CONFLICT");
        assertError(member.write(prepare + "/capture", "POST", memberCsrf, null), 403, "FORBIDDEN");
        capturePreparation(leader, leadCsrf, path, preparation, 201);
        assertError(leader.write(prepare + "?expectedVersion=1", "DELETE", leadCsrf, null), 409, "VERSION_CONFLICT");
        assertThat(leader.write(prepare + "?expectedVersion=2", "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(leader.write(prepare + "/capture", "POST", leadCsrf, null), 404, "NOT_FOUND");
        assertThat(json.readTree(member.get(path).body()).get("preparations")).isEmpty();
        var kept = json.readTree(member.get(taskPath).body());
        assertThat(kept.get("title").asString()).isEqualTo("자료 읽기");
        assertThat(kept.get("memo").asString()).isEqualTo("개인 메모");
        assertThat(kept.get("completedAt")).isEqualTo(json.readTree(completed.body()).get("completedAt"));
        assertThat(kept.get("source").isNull()).isTrue();
        assertThat(kept.get("dueAt").isNull()).isTrue();

        var addition = leader.postWithKey(path + "/preparations", UUID.randomUUID().toString(), leadCsrf,
                "{\"title\":\"마무리 전 준비\",\"assigneeMembershipId\":null,\"dueKind\":\"MEETING_START\",\"fixedDueAt\":null}");
        assertThat(addition.statusCode()).isEqualTo(201);
        String retained = path + "/preparations/" + json.readTree(addition.body()).get("id").asString();
        assertThat(leader.postWithKey(path + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "회차 마무리", List.of(), "")).statusCode()).isEqualTo(201);
        assertError(leader.write(retained, "PUT", leadCsrf, edit.toString()), 409, "INVALID_MEETING_STATE");
        assertError(leader.write(retained + "?expectedVersion=1", "DELETE", leadCsrf, null), 409, "INVALID_MEETING_STATE");
    }

    @Test
    void selectsImmutableTemplateVersionsForEachMeeting() throws Exception {
        var leader = signIn("template-version-leader", "양식 팀장");
        var member = signIn("template-version-member", "양식 멤버");
        var outside = signIn("template-version-outside", "외부인");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String catalog = team + "/templates";
        String create = """
                {"title":"공통 회고","kind":"REFLECTION","body":"첫 회고 원문"}
                """;
        String key = UUID.randomUUID().toString();
        assertError(member.postWithKey(catalog, key, memberCsrf, create), 403, "FORBIDDEN");
        var created = leader.postWithKey(catalog, key, leadCsrf, create);
        assertThat(created.statusCode()).isEqualTo(201);
        assertPrivateNoStore(created);
        var template = json.readTree(created.body());
        String history = catalog + "/" + template.get("id").asString() + "/versions";
        String original = template.get("latestVersionId").asString();
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        assertThat(leader.write(meeting + "/template-versions/" + original, "PUT", leadCsrf, null).statusCode()).isEqualTo(204);

        String replace = """
                {"title":"공통 회고","body":"두 번째 회고 원문","expectedVersion":1}
                """;
        String revisionKey = UUID.randomUUID().toString();
        var revision = leader.postWithKey(history, revisionKey, leadCsrf, replace);
        assertThat(revision.statusCode()).isEqualTo(201);
        var latest = json.readTree(revision.body());
        assertThat(leader.postWithKey(history, revisionKey, leadCsrf, replace).statusCode()).isEqualTo(200);
        assertError(leader.postWithKey(history, UUID.randomUUID().toString(), leadCsrf, replace), 409, "VERSION_CONFLICT");
        assertThat(json.readTree(leader.postWithKey(catalog, key, leadCsrf, create).body())).isEqualTo(template);
        assertThat(json.readTree(member.get(meeting + "/template-versions").body()).get("items").get(0).get("version")
                .get("body").asString()).isEqualTo("첫 회고 원문");
        var page = json.readTree(member.get(history + "?limit=1").body());
        assertThat(page.get("items")).containsExactly(latest);
        assertThat(json.readTree(member.get(history + "?limit=1&cursor=" + page.get("nextCursor").asString()).body())
                .get("items").get(0).get("id").asString()).isEqualTo(original);
        assertError(outside.get(history + "/" + original), 404, "NOT_FOUND");

        var finalized = leader.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "지난 회차", List.of(), ""));
        assertThat(finalized.statusCode()).isEqualTo(201);
        String next = team + "/meetings/" + json.readTree(finalized.body()).get("nextMeeting").get("id").asString();
        String newVersion = latest.get("id").asString();
        assertThat(leader.write(next + "/template-versions/" + newVersion, "PUT", leadCsrf, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(member.get(next + "/template-versions").body()).get("items").get(0).get("version")).isEqualTo(latest);
        String archive = catalog + "/" + template.get("id").asString() + "?expectedVersion=2";
        assertThat(leader.write(archive, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertThat(json.readTree(member.get(catalog).body()).get("items")).isEmpty();
        assertThat(json.readTree(member.get(history + "/" + original).body()).get("body").asString()).isEqualTo("첫 회고 원문");
        assertError(leader.write(next + "/template-versions/" + original, "PUT", leadCsrf, null), 404, "NOT_FOUND");
    }

    @Test
    void revalidatesChatAttachmentsWithCurrentRoomAccess() throws Exception {
        var owner = signIn("file-owner", "첨부 팀장");
        var member = signIn("file-member", "첨부 멤버");
        String csrf = csrfToken(owner);
        String team = createTeamPath(owner, csrf);
        assertThat(member.acceptInvitation(issue(owner, team + "/invitations", csrf).token(), csrfToken(member))
                .statusCode()).isEqualTo(200);
        String chat = team + "/chat";
        var sent = owner.upload(chat + "/files", UUID.randomUUID().toString(), csrf, "notes.txt",
                "sample".getBytes(StandardCharsets.UTF_8), null, "ATTACHMENT");
        assertThat(sent.statusCode()).isEqualTo(204);
        var message = json.readTree(member.get(chat).body()).path("items").get(0).path("id").asString();
        String path = chat + "/files/" + message;
        var initial = member.get(path);
        assertThat(initial.body()).isEqualTo("sample");
        var tag = initial.headers().firstValue("ETag").orElseThrow();
        var hit = member.conditional(path, tag);
        assertThat(hit.statusCode()).isEqualTo(304);
        assertThat(hit.body()).isEmpty();
        assertPrivateNoStore(hit);
        assertThat(hit.headers().firstValue("ETag")).contains(tag);
        assertThat(owner.conditional(path, tag).statusCode()).isEqualTo(200);
        assertThat(member.conditional(path + "?preview=true", tag).statusCode()).isEqualTo(200);
        jdbc.update("UPDATE memberships SET revoked_at = now() WHERE team_id = ? AND account_id = ?", pathId(team), accountId(member));
        assertError(member.conditional(path, tag), 404, "NOT_FOUND");
    }

    @Test
    void privateReuseRequiresSameOwnerCurrentVersionAndExplicitIntent() throws Exception {
        var a = signIn("private-reuse-a", "자료 소유자");
        var b = signIn("private-reuse-b", "다른 사용자");
        String csrf = csrfToken(a);
        String path = "/api/files?reusePrivate=true";
        String key = UUID.randomUUID().toString();
        byte[] first = "abcdef".getBytes(StandardCharsets.UTF_8);
        byte[] second = "abcdeg".getBytes(StandardCharsets.UTF_8);
        var result = a.upload(path, key, csrf, "a.txt", first, null, "ATTACHMENT");
        assertThat(result.statusCode()).isEqualTo(201);
        String file = "/api/files/" + json.readTree(result.body()).get("id").asString();
        String again = UUID.randomUUID().toString();
        var reused = a.upload(path, again, csrf, "a.txt", first, null, "ATTACHMENT");
        assertThat(reused.statusCode()).isEqualTo(200);
        assertThat(reused.body()).isEqualTo(result.body());
        assertError(a.upload("/api/files", again, csrf, "a.txt", first, null, "ATTACHMENT"),
                409, "IDEMPOTENCY_KEY_REUSED");
        assertError(a.upload(path, UUID.randomUUID().toString(), csrf, "a.txt", first,
                UUID.randomUUID().toString(), "ATTACHMENT"), 400, "VALIDATION_FAILED");
        assertThat(b.upload(path, UUID.randomUUID().toString(), csrfToken(b),
                "a.txt", first, null, "ATTACHMENT").statusCode()).isEqualTo(201);
        assertThat(a.upload(file + "/versions", UUID.randomUUID().toString(),
                csrf, "a.txt", second, null, "ATTACHMENT").statusCode()).isEqualTo(201);
        assertThat(a.upload(path, UUID.randomUUID().toString(), csrf,
                "a.txt", first, null, "ATTACHMENT").statusCode()).isEqualTo(201);
        assertThat(a.upload("/api/files", UUID.randomUUID().toString(), csrf,
                "a.txt", first, null, "ATTACHMENT").statusCode()).isEqualTo(201);
        assertThat(a.write(file, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        assertError(a.upload(path, again, csrf, "a.txt", first, null, "ATTACHMENT"), 404, "NOT_FOUND");
        assertThat(a.upload(path, UUID.randomUUID().toString(), csrf,
                "a.txt", second, null, "ATTACHMENT").statusCode()).isEqualTo(201);
    }

    private final class FileUser {
        final Browser browser;
        final String csrf;

        FileUser(String subject) throws Exception {
            browser = signIn(subject, "파일 사용자");
            csrf = csrfToken(browser);
        }

        String join(FileUser leader, String team) throws Exception {
            var invitation = issue(leader.browser, team + "/invitations", leader.csrf);
            assertThat(browser.acceptInvitation(invitation.token(), csrf).statusCode()).isEqualTo(200);
            return ownMembershipId(browser, team);
        }

        HttpResponse<String> send(Map<String, String> target, String source, String key) throws Exception {
            var fields = new java.util.HashMap<>(target);
            fields.put("kind", "ATTACHMENT");
            String path = source == null ? "/api/files" : "/api/files/" + source + "/versions";
            byte[] contents = (source == null ? "original" : "revision").getBytes(StandardCharsets.UTF_8);
            return browser.multipart(path, key, csrf, "report.txt", contents, fields);
        }

        HttpResponse<String> upload(Map<String, String> target) throws Exception {
            return send(target, null, UUID.randomUUID().toString());
        }

        HttpResponse<String> revise(Map<String, String> target, String source) throws Exception {
            return send(target, source, UUID.randomUUID().toString());
        }

        void revoke(String id) throws Exception {
            assertThat(browser.write("/api/files/" + id, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        }

        HttpResponse<String> restore(String path) throws Exception {
            return browser.write(path, "POST", csrf, null);
        }

        JsonNode catalog(String path) throws Exception {
            var response = browser.get(path);
            assertThat(response.statusCode()).as(path).isEqualTo(200);
            return json.readTree(response.body());
        }

        List<String> ids(String path) throws Exception {
            return catalog(path).get("items").valueStream().map(file -> file.get("id").asString()).toList();
        }
    }

    private String createdFile(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
        return json.readTree(response.body()).get("id").asString();
    }

    private static String restorePath(JsonNode item) {
        return "/api/files/" + item.get("id").asString() + "/restore?revokedAt="
                + URLEncoder.encode(item.get("revokedAt").asString(), StandardCharsets.UTF_8);
    }

    @Test
    void privateFileTrashRestoresEveryVersionAndRejectsOldConfirmations() throws Exception {
        var owner = new FileUser("trash-private-owner");
        var stranger = new FileUser("trash-private-stranger");
        String root = createdFile(owner.upload(Map.of("scope", "PRIVATE")));
        String path = "/api/files/" + root;
        String latest = createdFile(owner.browser.upload(path + "/versions", UUID.randomUUID().toString(), owner.csrf,
                "latest.txt", "두 번째".getBytes(StandardCharsets.UTF_8), null, "ATTACHMENT"));
        String trash = "/api/files/trash";
        var revoked = Instant.ofEpochMilli(System.currentTimeMillis());
        when(clock.instant()).thenReturn(revoked);
        owner.revoke(latest);

        var response = owner.browser.get(trash);
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        var page = json.readTree(response.body());
        assertThat(Instant.parse(page.get("serverTime").asString())).isEqualTo(revoked);
        assertThat(page.get("items")).hasSize(1);
        var item = page.get("items").get(0);
        assertThat(item.propertyNames()).containsExactlyInAnyOrder("id", "name", "versionCount", "revokedAt", "expiresAt");
        assertThat(item.get("id").asString()).isEqualTo(root);
        assertThat(item.get("name").asString()).isEqualTo("latest.txt");
        assertThat(item.get("versionCount").asInt()).isEqualTo(2);
        assertThat(Instant.parse(item.get("revokedAt").asString())).isEqualTo(revoked);
        assertThat(Instant.parse(item.get("expiresAt").asString())).isEqualTo(revoked.plus(Duration.ofDays(30)));
        String restore = restorePath(item);
        assertError(new Browser().get(trash), 401, "AUTH_REQUIRED");
        assertThat(stranger.ids(trash)).isEmpty();
        assertError(stranger.restore(restore), 404, "NOT_FOUND");
        assertError(owner.browser.write(restore, "POST", null, null), 403, "CSRF_INVALID");
        assertError(owner.restore(path + "/restore?revokedAt=invalid"), 400, "VALIDATION_FAILED");
        assertThat(owner.ids("/api/files")).isEmpty();
        assertError(owner.browser.get(path + "/content"), 404, "NOT_FOUND");

        var restored = owner.restore(restore);
        assertThat(restored.statusCode()).as(restored.body()).isEqualTo(204);
        assertPrivateNoStore(restored);
        assertThat(owner.ids(trash)).isEmpty();
        assertThat(owner.ids("/api/files")).containsExactlyInAnyOrder(root, latest);
        assertThat(owner.browser.get(path + "/content").body()).isEqualTo("original");
        assertThat(owner.browser.get("/api/files/" + latest + "/content").body()).isEqualTo("두 번째");
        assertError(stranger.browser.get(path + "/content"), 404, "NOT_FOUND");
        assertError(owner.restore(restore), 409, "VERSION_CONFLICT");

        when(clock.instant()).thenReturn(revoked.plusSeconds(1));
        owner.revoke(root);
        assertError(owner.restore(restore), 409, "VERSION_CONFLICT");
        assertThat(owner.ids("/api/files")).isEmpty();
        var newer = owner.catalog(trash).get("items").get(0);
        assertThat(restorePath(newer)).isNotEqualTo(restore);
        assertThat(owner.restore(restorePath(newer)).statusCode()).isEqualTo(204);
    }

    @Test
    void privateFileTrashPaginatesByFileAndRejectsInvalidScopes() throws Exception {
        var owner = new FileUser("trash-private-paging");
        var target = Map.of("scope", "PRIVATE");
        String first = createdFile(owner.upload(target));
        String second = createdFile(owner.upload(target));
        String active = createdFile(owner.upload(target));
        owner.revoke(first);
        owner.revoke(second);
        String trash = "/api/files/trash?";
        var page = owner.catalog(trash + "limit=1");
        assertThat(page.get("items")).hasSize(1);
        var start = page.get("items").get(0);
        String cursor = page.get("nextCursor").asString();
        assertThat(owner.restore(restorePath(start)).statusCode()).isEqualTo(204);
        var next = owner.catalog(trash + "limit=1&cursor=" + cursor);
        assertThat(next.get("items")).hasSize(1);
        assertThat(next.get("nextCursor").isNull()).isTrue();
        assertThat(List.of(start.get("id").asString(), next.get("items").get(0).get("id").asString()))
                .containsExactlyInAnyOrder(first, second);
        assertThat(owner.ids("/api/files")).containsExactlyInAnyOrder(active, start.get("id").asString());
        for (String invalid : List.of("limit=0", "limit=101", "cursor=bad", "teamId=" + first + "&meetingId=" + second,
                "preparationId=" + first, "goalId=" + first)) {
            assertError(owner.browser.get(trash + invalid), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    void teamFileTrashRequiresCurrentMembershipAndManagementPermission() throws Exception {
        var leader = new FileUser("trash-team-leader");
        var owner = new FileUser("trash-team-owner");
        var peer = new FileUser("trash-team-peer");
        String team = createTeamPath(leader.browser, leader.csrf);
        String member = owner.join(leader, team);
        peer.join(leader, team);
        String tid = team.substring(team.lastIndexOf('/') + 1);
        String root = createdFile(owner.upload(Map.of("scope", "TEAM", "teamId", tid)));
        owner.revoke(root);
        String trash = "/api/files/trash?teamId=" + tid;
        assertThat(owner.ids("/api/files/trash")).isEmpty();
        assertThat(owner.ids(trash)).containsExactly(root);
        assertThat(peer.ids(trash)).isEmpty();
        String restore = restorePath(leader.catalog(trash).get("items").get(0));
        assertError(peer.restore(restore), 403, "FORBIDDEN");
        assertThat(leader.browser.write(team + "/members/" + member, "DELETE", leader.csrf, null).statusCode())
                .isEqualTo(204);
        assertError(owner.browser.get(trash), 404, "NOT_FOUND");
        assertError(owner.restore(restore), 404, "NOT_FOUND");
        assertThat(peer.ids(team + "/file-versions")).isEmpty();
        assertThat(leader.restore(restore).statusCode()).isEqualTo(204);
        assertThat(peer.ids(team + "/file-versions")).containsExactly(root);
        assertError(owner.browser.get("/api/files/" + root + "/content"), 404, "NOT_FOUND");
    }

    @Test
    void meetingFileTrashRestoresOriginalAndLinkedVersionInTheirOwnMeetings() throws Exception {
        var leader = new FileUser("trash-meeting-leader");
        var owner = new FileUser("trash-meeting-owner");
        String team = createTeamPath(leader.browser, leader.csrf);
        owner.join(leader, team);
        String meeting = createMeetingPath(leader.browser, leader.csrf, team, UNSCHEDULED_MEETING);
        String mid = meetingId(meeting).toString();
        var target = Map.of("scope", "MEETING", "meetingId", mid);
        String first = createdFile(owner.upload(target));
        String latest = createdFile(owner.revise(target, first));
        var done = leader.browser.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leader.csrf,
                finalizationWrite(1, "회차 마침", List.of(), ""));
        assertThat(done.statusCode()).isEqualTo(201);
        String next = json.readTree(done.body()).get("nextMeeting").get("id").asString();
        assertThat(leader.browser.write(team + "/meetings/" + next + "/files/" + latest,
                "PUT", leader.csrf, null).statusCode()).isEqualTo(204);
        owner.revoke(latest);
        String trash = "/api/files/trash?meetingId=";
        String files = "/api/files?meetingId=";
        assertThat(owner.ids(trash + mid)).containsExactly(first);
        assertThat(owner.ids(trash + next)).containsExactly(first);
        assertThat(leader.ids(files + mid)).isEmpty();
        assertThat(leader.ids(files + next)).isEmpty();
        String restore = restorePath(owner.catalog(trash + next).get("items").get(0));
        assertThat(owner.restore(restore).statusCode()).isEqualTo(204);
        assertThat(leader.ids(files + mid)).containsExactly(first);
        assertThat(leader.ids(files + next)).containsExactly(latest);
        assertThat(leader.ids(team + "/file-versions")).containsExactly(latest);
        assertThat(owner.ids(trash + mid)).isEmpty();
        assertThat(owner.ids(trash + next)).isEmpty();
    }

    @Test
    void taskFileTrashFiltersAssignmentsAndRechecksTheCurrentAssigneeOnRestore() throws Exception {
        var leader = new FileUser("trash-task-leader");
        var owner = new FileUser("trash-task-owner");
        String team = createTeamPath(leader.browser, leader.csrf);
        String tid = team.substring(team.lastIndexOf('/') + 1);
        String assignee = owner.join(leader, team);
        String meeting = createMeetingPath(leader.browser, leader.csrf, team, withPreparations(
                preparationWrite("제출", assignee, null)));
        String mid = meetingId(meeting).toString();
        String pid = json.readTree(owner.browser.get(meeting).body()).get("preparations").get(0).get("id").asString();
        var goal = json.createObjectNode().put("action", "goal").putNull("id").put("title", "문서 점검")
                .put("owner", assignee).put("state", "DOING").put("notes", "").put("due", "");
        assertThat(leader.browser.postWithKey(team + "/board", UUID.randomUUID().toString(), leader.csrf,
                goal.toString()).statusCode()).isEqualTo(204);
        String gid = json.readTree(owner.browser.get(team + "/board").body()).get("goals").get(0).get("id").asString();
        String prep = createdFile(owner.upload(Map.of("scope", "MEETING", "meetingId", mid, "preparationId", pid)));
        String board = createdFile(owner.upload(Map.of("scope", "TEAM", "teamId", tid, "goalId", gid)));
        owner.revoke(prep);
        owner.revoke(board);
        String teamTrash = "/api/files/trash?teamId=" + tid;
        String prepQuery = "?meetingId=" + mid + "&preparationId=" + pid;
        String prepTrash = "/api/files/trash" + prepQuery;
        String goalTrash = teamTrash + "&goalId=" + gid;
        assertThat(owner.ids(teamTrash)).containsExactlyInAnyOrder(prep, board);
        assertThat(owner.ids(prepTrash)).containsExactly(prep);
        assertThat(owner.ids(goalTrash)).containsExactly(board);
        String restore = restorePath(owner.catalog(prepTrash).get("items").get(0));
        var edit = (ObjectNode) json.readTree(preparationWrite("제출", ownMembershipId(leader.browser, team), null));
        assertThat(leader.browser.write(meeting + "/preparations/" + pid, "PUT", leader.csrf,
                edit.put("expectedVersion", 1).toString()).statusCode()).isEqualTo(200);
        assertThat(owner.ids(teamTrash)).containsExactly(board);
        assertThat(owner.ids(prepTrash)).isEmpty();
        assertThat(owner.restore(restore).statusCode()).isIn(403, 404);
        assertThat(owner.ids("/api/files" + prepQuery)).isEmpty();
        assertThat(leader.restore(restore).statusCode()).isEqualTo(204);
        assertThat(owner.ids("/api/files" + prepQuery)).containsExactly(prep);
        assertThat(owner.restore(restorePath(owner.catalog(goalTrash).get("items").get(0))).statusCode()).isEqualTo(204);
        assertThat(owner.ids("/api/files?teamId=" + tid + "&goalId=" + gid)).containsExactly(board);
        assertThat(leader.ids(teamTrash)).isEmpty();
    }

    @Test
    void expiredPrivateFileVersionsStayGoneOnConditionalReadsAndUploadRetries() throws Exception {
        var owner = new FileUser("expired-private-file");
        var target = Map.of("scope", "PRIVATE");
        String key = UUID.randomUUID().toString();
        String revisionKey = UUID.randomUUID().toString();
        String original = createdFile(owner.send(target, null, key));
        String revision = createdFile(owner.send(target, original, revisionKey));
        String other = createdFile(owner.upload(target));
        String path = "/api/files/" + revision;
        var content = owner.browser.get(path + "/content");
        assertThat(content.body()).isEqualTo("revision");
        String tag = content.headers().firstValue("ETag").orElseThrow();
        assertThat(owner.browser.write(path, "DELETE", owner.csrf, null).statusCode()).isEqualTo(204);
        assertError(owner.browser.conditional(path + "/content", tag), 404, "NOT_FOUND");

        UUID root = UUID.fromString(original);
        assertThat(jdbc.update("""
                UPDATE file_assets SET revoked_at = revoked_at - interval '31 days'
                WHERE root_id = ? AND revoked_at IS NOT NULL
                """, root)).isEqualTo(2);
        assertThat(revokedFileCleanup.purgeExpired()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM file_assets WHERE root_id = ?", Integer.class, root)).isZero();
        assertError(owner.browser.get("/api/files/" + original + "/content"), 404, "NOT_FOUND");
        assertError(owner.browser.conditional(path + "/content", tag), 404, "NOT_FOUND");
        assertError(owner.send(target, null, key), 404, "NOT_FOUND");
        assertError(owner.send(target, original, revisionKey), 404, "NOT_FOUND");
        assertThat(owner.ids("/api/files")).containsExactly(other);
        assertThat(owner.browser.get("/api/files/" + other + "/content").body()).isEqualTo("original");
    }

    @Test
    void expiredMeetingFilesLoseOnlyAutomaticLinksAndKeepEveryVersionUsedByAnotherMeeting() throws Exception {
        var leader = new FileUser("expired-meeting-files");
        String team = createTeamPath(leader.browser, leader.csrf);
        String meeting = createMeetingPath(leader.browser, leader.csrf, team, UNSCHEDULED_MEETING);
        var target = Map.of("scope", "MEETING", "meetingId", meetingId(meeting).toString());
        String local = createdFile(leader.upload(target));
        String localRevision = createdFile(leader.revise(target, local));
        String shared = createdFile(leader.upload(target));
        String sharedRevision = createdFile(leader.revise(target, shared));
        assertThat(leader.ids("/api/files?meetingId=" + meetingId(meeting))).containsExactlyInAnyOrder(local, shared);
        var done = leader.browser.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leader.csrf,
                finalizationWrite(1, "회차 마침", List.of(), ""));
        assertThat(done.statusCode()).isEqualTo(201);
        String next = json.readTree(done.body()).get("nextMeeting").get("id").asString();
        assertThat(leader.browser.write(team + "/meetings/" + next + "/files/" + sharedRevision,
                "PUT", leader.csrf, null).statusCode()).isEqualTo(204);
        assertThat(leader.ids("/api/files?meetingId=" + next)).containsExactly(sharedRevision);
        for (String id : List.of(local, shared)) {
            assertThat(leader.browser.write("/api/files/" + id, "DELETE", leader.csrf, null).statusCode()).isEqualTo(204);
        }

        UUID localRoot = UUID.fromString(local), sharedRoot = UUID.fromString(shared);
        try {
            assertThat(jdbc.update("""
                    UPDATE file_assets SET revoked_at = revoked_at - interval '31 days'
                    WHERE root_id IN (?, ?) AND revoked_at IS NOT NULL
                    """, localRoot, sharedRoot)).isEqualTo(4);
            assertThat(revokedFileCleanup.purgeExpired()).isEqualTo(2);
            assertThat(revokedFileCleanup.purgeExpired()).isZero();
            assertThat(jdbc.queryForList("SELECT id FROM file_assets WHERE root_id IN (?, ?) ORDER BY version",
                    UUID.class, localRoot, sharedRoot)).containsExactly(sharedRoot, UUID.fromString(sharedRevision));
            assertThat(jdbc.queryForList("SELECT file_id FROM meeting_file_versions WHERE meeting_id = ?",
                    UUID.class, meetingId(meeting))).containsExactly(sharedRoot);
            assertThat(jdbc.queryForList("SELECT file_id FROM meeting_file_versions WHERE meeting_id = ?",
                    UUID.class, UUID.fromString(next))).containsExactly(UUID.fromString(sharedRevision));
            for (String id : List.of(local, localRevision, shared, sharedRevision)) {
                assertError(leader.browser.get("/api/files/" + id + "/content"), 404, "NOT_FOUND");
            }
        } finally {
            // Leave no expired test files in the shared integration database.
            jdbc.update("UPDATE file_assets SET revoked_at = now() WHERE root_id IN (?, ?) AND revoked_at IS NOT NULL",
                    localRoot, sharedRoot);
        }
    }

    @Test
    void teamFilesWorkBeforeAnyMeetingAndStayInsideTheirTeam() throws Exception {
        var leader = new FileUser("team-file-leader");
        var member = new FileUser("team-file-member");
        var outside = new FileUser("team-file-outside");
        String team = createTeamPath(leader.browser, leader.csrf);
        member.join(leader, team);
        String otherTeam = createTeamPath(outside.browser, outside.csrf);
        var target = Map.of("scope", "TEAM", "teamId", team.substring(team.lastIndexOf('/') + 1));
        String key = UUID.randomUUID().toString();
        var saved = member.send(target, null, key);
        String id = createdFile(saved);
        var file = json.readTree(saved.body());
        assertThat(file.get("scope").asString()).isEqualTo("TEAM");
        assertThat(file.get("meetingId").isNull()).isTrue();
        var retry = member.send(target, null, key);
        assertThat(retry.statusCode()).isEqualTo(200);
        assertThat(json.readTree(retry.body()).get("id").asString()).isEqualTo(id);
        assertThat(leader.ids(team + "/file-versions")).containsExactly(id);
        assertThat(member.ids("/api/files")).isEmpty();
        assertThat(outside.ids(otherTeam + "/file-versions")).isEmpty();
        assertError(outside.browser.get(team + "/file-versions"), 404, "NOT_FOUND");
        assertError(outside.upload(target), 404, "NOT_FOUND");
        assertError(outside.browser.get("/api/files/" + id + "/content"), 404, "NOT_FOUND");
        String latest = createdFile(member.revise(target, id));
        assertThat(leader.ids(team + "/file-versions")).containsExactly(latest);
        assertThat(leader.browser.get("/api/files/" + id + "/content").body()).isEqualTo("original");
        assertThat(leader.browser.get("/api/files/" + latest + "/content").body()).isEqualTo("revision");

        String meeting = createMeetingPath(leader.browser, leader.csrf, team, UNSCHEDULED_MEETING);
        String other = createMeetingPath(outside.browser, outside.csrf, otherTeam, UNSCHEDULED_MEETING);
        String link = "/files/" + latest;
        assertError(outside.browser.write(other + link, "PUT", outside.csrf, null), 404, "NOT_FOUND");
        assertThat(leader.browser.write(meeting + link, "PUT", leader.csrf, null).statusCode()).isEqualTo(204);
        String attachments = "/api/files?meetingId=" + meetingId(meeting);
        assertThat(member.ids(attachments)).containsExactly(latest);
        assertThat(member.browser.write("/api/files/" + latest, "DELETE", member.csrf, null).statusCode()).isEqualTo(204);
        assertThat(leader.ids(attachments)).isEmpty();
        assertThat(leader.ids(team + "/file-versions")).isEmpty();
        assertError(leader.browser.get("/api/files/" + id + "/content"), 404, "NOT_FOUND");
        assertError(leader.browser.get("/api/files/" + latest + "/content"), 404, "NOT_FOUND");
    }

    @Test
    void preparationFilesRespectAssignmentAndCompletionWithoutOpeningGeneralUploads() throws Exception {
        var leader = new FileUser("prep-file-leader");
        var member = new FileUser("prep-file-assignee");
        var peer = new FileUser("prep-file-peer");
        String team = createTeamPath(leader.browser, leader.csrf);
        String assignee = member.join(leader, team);
        peer.join(leader, team);
        String meeting = createMeetingPath(leader.browser, leader.csrf, team, withPreparations(
                preparationWrite("제출물", assignee, null) + "," + preparationWrite("공통", null, null)));
        String mid = meetingId(meeting).toString();
        var preparations = json.readTree(member.browser.get(meeting).body()).get("preparations");
        String pid = preparations.get(0).get("id").asString();
        String commonId = preparations.get(1).get("id").asString();
        var assigned = Map.of("scope", "MEETING", "meetingId", mid, "preparationId", pid);
        var common = Map.of("scope", "MEETING", "meetingId", mid, "preparationId", commonId);
        var general = Map.of("scope", "MEETING", "meetingId", mid);
        String list = "/api/files?meetingId=" + mid + "&preparationId=";
        assertThat(member.catalog(list + pid).get("canUpload").asBoolean()).isTrue();
        assertThat(peer.catalog(list + pid).get("canUpload").asBoolean()).isFalse();
        assertThat(peer.catalog(list + commonId).get("canUpload").asBoolean()).isTrue();
        String key = UUID.randomUUID().toString();
        String first = createdFile(member.send(assigned, null, key));
        assertError(member.send(common, null, key), 409, "IDEMPOTENCY_KEY_REUSED");
        assertError(peer.upload(assigned), 403, "FORBIDDEN");
        assertError(member.revise(general, first), 400, "VALIDATION_FAILED");
        var revision = member.revise(assigned, first);
        String second = createdFile(revision);
        assertThat(json.readTree(revision.body()).get("preparationId").asString()).isEqualTo(pid);
        String shared = createdFile(peer.upload(common));
        assertThat(peer.ids(list + pid)).containsExactly(second);
        assertThat(member.ids(list + commonId)).containsExactly(shared);

        var scheduled = updateSchedule(leader.browser, leader.csrf, meeting, scheduleWrite("NOW", null, 1));
        String planned = createdFile(member.upload(assigned));
        String fromLeader = createdFile(leader.upload(assigned));
        var closed = leader.browser.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leader.csrf,
                finalizationWrite(scheduled.get("version").asInt(), "회차 마무리", List.of(), ""));
        assertThat(closed.statusCode()).isEqualTo(201);
        assertThat(member.catalog(list + pid).get("canUpload").asBoolean()).isTrue();
        assertThat(member.catalog(list + commonId).get("canUpload").asBoolean()).isFalse();
        assertThat(leader.catalog(list + commonId).get("canUpload").asBoolean()).isTrue();
        String after = createdFile(member.upload(assigned));
        String afterLeader = createdFile(leader.upload(assigned));
        assertError(peer.upload(assigned), 403, "FORBIDDEN");
        assertError(member.upload(general), 403, "FORBIDDEN");
        assertError(member.upload(common), 403, "FORBIDDEN");
        String commonAfter = createdFile(leader.upload(common));
        assertThat(peer.ids(list + pid)).containsExactlyInAnyOrder(second, planned, fromLeader, after, afterLeader);
        assertThat(peer.ids(list + commonId)).containsExactlyInAnyOrder(shared, commonAfter);
    }

    @Test
    void preparationFileWritesRecheckTheCurrentMeetingAssigneeAndItem() throws Exception {
        var leader = new FileUser("prep-change-leader");
        var member = new FileUser("prep-change-member");
        String team = createTeamPath(leader.browser, leader.csrf);
        String assignee = member.join(leader, team);
        String meeting = createMeetingPath(leader.browser, leader.csrf, team, withPreparations(
                preparationWrite("발표", assignee, null) + "," + preparationWrite("예제", null, null)));
        String mid = meetingId(meeting).toString();
        var items = json.readTree(member.browser.get(meeting).body()).get("preparations");
        String pid = items.get(0).get("id").asString();
        String commonId = items.get(1).get("id").asString();
        var assigned = Map.of("scope", "MEETING", "meetingId", mid, "preparationId", pid);
        var common = Map.of("scope", "MEETING", "meetingId", mid, "preparationId", commonId);
        String first = createdFile(member.upload(assigned));
        String shared = createdFile(member.upload(common));
        String otherTeam = createTeamPath(leader.browser, leader.csrf);
        String other = createMeetingPath(leader.browser, leader.csrf, otherTeam, UNSCHEDULED_MEETING);
        String otherId = meetingId(other).toString();
        assertError(leader.upload(Map.of("scope", "MEETING", "meetingId", otherId, "preparationId", pid)), 404, "NOT_FOUND");
        assertError(member.browser.get("/api/files?meetingId=" + otherId + "&preparationId=" + pid), 404, "NOT_FOUND");

        String item = meeting + "/preparations/" + pid;
        String newOwner = ownMembershipId(leader.browser, team);
        var edit = (ObjectNode) json.readTree(preparationWrite("발표", newOwner, null));
        assertThat(leader.browser.write(item, "PUT", leader.csrf, edit.put("expectedVersion", 1).toString())
                .statusCode()).isEqualTo(200);
        assertError(member.upload(assigned), 403, "FORBIDDEN");
        assertError(member.revise(assigned, first), 403, "FORBIDDEN");
        assertThat(leader.browser.write(item + "?expectedVersion=2", "DELETE", leader.csrf, null).statusCode()).isEqualTo(204);
        assertError(leader.upload(assigned), 404, "NOT_FOUND");
        assertError(leader.revise(assigned, first), 404, "NOT_FOUND");
        String list = "/api/files?meetingId=" + mid + "&preparationId=";
        assertError(member.browser.get(list + pid), 404, "NOT_FOUND");
        assertThat(leader.browser.write(meeting + "/cancel", "POST", leader.csrf, versionWrite(1)).statusCode()).isEqualTo(200);
        assertError(leader.upload(common), 409, "INVALID_MEETING_STATE");
        assertError(member.revise(common, shared), 409, "INVALID_MEETING_STATE");
        assertThat(member.ids(list + commonId)).containsExactly(shared);
        assertThat(member.catalog(list + commonId).get("canUpload").asBoolean()).isFalse();
    }

    @Test
    void teamGoalFilesFollowTheCurrentOwnerAndRejectMixedScopes() throws Exception {
        var leader = new FileUser("goal-file-leader");
        var member = new FileUser("goal-file-member");
        var peer = new FileUser("goal-file-peer");
        String team = createTeamPath(leader.browser, leader.csrf);
        String tid = team.substring(team.lastIndexOf('/') + 1);
        String owner = member.join(leader, team);
        String next = peer.join(leader, team);
        String board = team + "/board";
        var goal = json.createObjectNode().put("action", "goal").putNull("id").put("title", "프로젝트 제출")
                .put("owner", owner).put("state", "DOING").put("notes", "").put("due", "");
        assertThat(leader.browser.postWithKey(board, UUID.randomUUID().toString(), leader.csrf, goal.toString())
                .statusCode()).isEqualTo(204);
        var saved = json.readTree(member.browser.get(board).body()).get("goals").get(0);
        String gid = saved.get("id").asString();
        var target = Map.of("scope", "TEAM", "teamId", tid, "goalId", gid);
        var plain = Map.of("scope", "TEAM", "teamId", tid);
        String list = "/api/files?teamId=" + tid + "&goalId=" + gid;
        String key = UUID.randomUUID().toString();
        String first = createdFile(member.send(target, null, key));
        assertError(member.send(plain, null, key), 409, "IDEMPOTENCY_KEY_REUSED");
        assertError(member.revise(plain, first), 400, "VALIDATION_FAILED");
        var revision = member.revise(target, first);
        String second = createdFile(revision);
        assertThat(json.readTree(revision.body()).get("goalId").asString()).isEqualTo(gid);
        assertThat(member.catalog(list).get("items").get(0).get("canRevise").asBoolean()).isTrue();
        String fromLeader = createdFile(leader.upload(target));
        String unrelated = createdFile(peer.upload(plain));
        assertError(peer.upload(target), 403, "FORBIDDEN");
        assertThat(peer.ids(list)).containsExactlyInAnyOrder(second, fromLeader);
        assertThat(peer.ids(team + "/file-versions")).containsExactlyInAnyOrder(second, fromLeader, unrelated);
        assertThat(peer.browser.get("/api/files/" + second + "/content").body()).isEqualTo("revision");
        goal.put("id", gid).put("version", saved.get("version").asInt()).put("owner", next).put("state", "DONE");
        assertThat(leader.browser.postWithKey(board, UUID.randomUUID().toString(), leader.csrf, goal.toString())
                .statusCode()).isEqualTo(204);
        assertError(member.upload(target), 403, "FORBIDDEN");
        assertError(member.revise(target, second), 403, "FORBIDDEN");
        var oldAccess = member.catalog(list);
        assertThat(oldAccess.get("canUpload").asBoolean()).isFalse();
        assertThat(oldAccess.get("items")).allSatisfy(file -> assertThat(file.get("canRevise").asBoolean()).isFalse());
        assertThat(peer.catalog(list).get("canUpload").asBoolean()).isTrue();
        String after = createdFile(peer.upload(target));
        assertThat(member.ids(list)).containsExactlyInAnyOrder(second, fromLeader, after);

        String otherTeam = createTeamPath(leader.browser, leader.csrf);
        String other = otherTeam.substring(otherTeam.lastIndexOf('/') + 1);
        assertError(leader.upload(Map.of("scope", "TEAM", "teamId", other, "goalId", gid)), 404, "NOT_FOUND");
        assertError(leader.browser.get("/api/files?teamId=" + other + "&goalId=" + gid), 404, "NOT_FOUND");
        for (var invalid : List.of(Map.of("scope", "TEAM"), Map.of("scope", "MEETING"),
                Map.of("scope", "PRIVATE", "teamId", tid), Map.of("scope", "PRIVATE", "goalId", gid),
                Map.of("scope", "TEAM", "teamId", tid, "preparationId", gid),
                Map.of("scope", "TEAM", "teamId", tid, "meetingId", gid),
                Map.of("scope", "MEETING", "meetingId", tid, "goalId", gid))) {
            assertError(member.upload(invalid), 400, "VALIDATION_FAILED");
        }
        for (String query : List.of("goalId=" + gid, "preparationId=" + gid,
                "meetingId=" + tid + "&goalId=" + gid, "teamId=" + tid + "&preparationId=" + gid)) {
            assertError(member.browser.get("/api/files?" + query), 400, "VALIDATION_FAILED");
        }
    }

    @Test
    void officeUploadTagsMatchImmutableBytesButNeverGrantReadAccess() throws Exception {
        var member = signIn("office-author", "문서 작성자");
        var outside = signIn("office-outsider", "다른 계정");
        String csrf = csrfToken(member);
        String key = UUID.randomUUID().toString();
        String files = "/api/files";
        byte[] first = hangulPackage("첫 번째");
        byte[] second = hangulPackage("두 번째");
        var rejected = member.upload(files, key, csrf, "fake.docx", first, null, "ATTACHMENT");
        assertError(rejected, 400, "FILE_TYPE_UNSUPPORTED");
        assertThat(rejected.headers().firstValue("X-File-ETag")).isEmpty();
        var saved = member.upload(files, key, csrf, "report.hwpx", first, null, "ATTACHMENT");
        assertThat(saved.statusCode()).isEqualTo(201);
        assertPrivateNoStore(saved);
        var version = json.readTree(saved.body());
        var original = files + "/" + version.get("id").asString();
        var tag = saved.headers().firstValue("X-File-ETag").orElseThrow();
        var replay = member.upload(files, key, csrf, "report.hwpx", first, null, "ATTACHMENT");
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("X-File-ETag")).contains(tag);
        var conflict = member.upload(files, key, csrf, "report.hwpx", second, null, "ATTACHMENT");
        assertError(conflict, 409, "IDEMPOTENCY_KEY_REUSED");
        assertThat(conflict.headers().firstValue("X-File-ETag")).isEmpty();
        var downloaded = member.client.send(HttpRequest.newBuilder(app(original + "/content")).build(),
                HttpResponse.BodyHandlers.ofByteArray());
        assertThat(downloaded.body()).isEqualTo(first);
        assertThat(downloaded.headers().firstValue("ETag")).contains(tag);
        assertThat(member.conditional(original + "/content", tag).statusCode()).isEqualTo(304);
        assertError(outside.conditional(original + "/content", tag), 404, "NOT_FOUND");
        String updateKey = UUID.randomUUID().toString();
        var updated = member.upload(original + "/versions", updateKey, csrf, "report.hwpx", second, null, "ATTACHMENT");
        assertThat(updated.statusCode()).isEqualTo(201);
        var nextTag = updated.headers().firstValue("X-File-ETag").orElseThrow();
        assertThat(nextTag).isNotEqualTo(tag);
        var current = files + "/" + json.readTree(updated.body()).get("id").asString();
        var different = member.client.send(HttpRequest.newBuilder(app(current + "/content"))
                .header("If-None-Match", tag).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(different.statusCode()).isEqualTo(200);
        assertThat(different.body()).isEqualTo(second);
        assertThat(different.headers().firstValue("ETag")).contains(nextTag);
        assertThat(member.conditional(current + "/content", nextTag).statusCode()).isEqualTo(304);
        assertThat(member.write(current, "DELETE", csrf, null).statusCode()).isEqualTo(204);
        assertError(member.conditional(current + "/content", nextTag), 404, "NOT_FOUND");
        assertError(member.conditional(original + "/content", tag), 404, "NOT_FOUND");
    }

    private static byte[] hangulPackage(String text) throws IOException {
        var bytes = new java.io.ByteArrayOutputStream();
        try (var zip = new java.util.zip.ZipOutputStream(bytes)) {
            var parts = Map.of("mimetype", "application/hwp+zip", "Contents/content.hpf", "<package/>",
                    "Contents/section0.xml", "<sec><p>" + text + "</p></sec>");
            for (var part : parts.entrySet()) {
                zip.putNextEntry(new java.util.zip.ZipEntry(part.getKey()));
                zip.write(part.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    void validatesFileUploadsAndProtectsOriginalVersionsAndDownloads() throws Exception {
        var leader = signIn("asset-leader", "자료 팀장");
        var member = signIn("asset-member", "자료 멤버");
        var outside = signIn("asset-outside", "외부인");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String meetingId = meetingId(meeting).toString();
        String files = "/api/files";
        String key = UUID.randomUUID().toString();
        byte[] first = "팀 파일 첫 원문".getBytes(StandardCharsets.UTF_8);
        byte[] second = "팀 파일 새 원문".getBytes(StandardCharsets.UTF_8);
        assertError(member.upload(files, key, memberCsrf, "notes.png", first, meetingId, "ATTACHMENT"),
                400, "FILE_TYPE_UNSUPPORTED");
        assertError(member.upload(files, key, memberCsrf, "big.txt", new byte[10 * 1024 * 1024 + 1], meetingId, "ATTACHMENT"),
                413, "FILE_TOO_LARGE");
        assertError(member.upload(files, key, memberCsrf, "notes.txt", first, meetingId, "CAPTURE"), 400, "FILE_TYPE_UNSUPPORTED");
        assertThat(json.readTree(member.get(files + "?meetingId=" + meetingId).body()).get("items")).isEmpty();

        var privateFile = member.upload(files, UUID.randomUUID().toString(), memberCsrf,
                "private.txt", "개인 원문".getBytes(StandardCharsets.UTF_8), null, "ATTACHMENT");
        assertThat(privateFile.statusCode()).isEqualTo(201);
        String privatePath = files + "/" + json.readTree(privateFile.body()).get("id").asString();
        assertError(leader.get(privatePath + "/content"), 404, "NOT_FOUND");
        assertError(outside.get(privatePath + "/content"), 404, "NOT_FOUND");
        assertThat(member.get(privatePath + "/content").body()).isEqualTo("개인 원문");
        assertThat(json.readTree(leader.get(files).body()).get("items")).isEmpty();

        var saved = member.upload(files, key, memberCsrf, "notes.txt", first, meetingId, "ATTACHMENT");
        assertThat(saved.statusCode()).isEqualTo(201);
        assertThat(saved.headers().firstValue("X-File-ETag")).isEmpty();
        var original = json.readTree(saved.body());
        String originalId = original.get("id").asString();
        String originalPath = files + "/" + originalId;
        var downloaded = leader.get(originalPath + "/content");
        assertThat(downloaded.body()).isEqualTo("팀 파일 첫 원문");
        var tag = downloaded.headers().firstValue("ETag").orElseThrow();
        assertThat(leader.conditional(originalPath + "/content", tag).statusCode()).isEqualTo(304);
        assertError(outside.conditional(originalPath + "/content", tag), 404, "NOT_FOUND");
        assertPrivateNoStore(downloaded);
        assertThat(downloaded.headers().firstValue("Content-Disposition")).hasValueSatisfying(value ->
                assertThat(value).startsWith("attachment").contains("notes.txt"));
        assertThat(downloaded.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertError(outside.get(originalPath + "/content"), 404, "NOT_FOUND");
        assertError(outside.get(files + "?meetingId=" + meetingId), 404, "NOT_FOUND");
        assertThat(member.upload(files, key, memberCsrf, "notes.txt", first, meetingId, "ATTACHMENT").statusCode()).isEqualTo(200);
        assertError(member.upload(files, key, memberCsrf, "notes.txt", second, meetingId, "ATTACHMENT"),
                409, "IDEMPOTENCY_KEY_REUSED");

        var done = leader.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "회차 마침", List.of(), ""));
        assertThat(done.statusCode()).isEqualTo(201);
        assertThat(member.upload(files, key, memberCsrf, "notes.txt", first, meetingId, "ATTACHMENT").statusCode()).isEqualTo(200);
        String nextId = json.readTree(done.body()).get("nextMeeting").get("id").asString();
        String revisionKey = UUID.randomUUID().toString();
        var revision = member.upload(originalPath + "/versions", revisionKey, memberCsrf, "notes.txt", second, meetingId, "ATTACHMENT");
        assertThat(revision.statusCode()).isEqualTo(201);
        var latest = json.readTree(revision.body());
        String latestId = latest.get("id").asString();
        assertThat(latest.get("sourceFileId").asString()).isEqualTo(originalId);
        assertThat(latest.get("rootFileId").asString()).isEqualTo(originalId);
        assertThat(latest.get("version").asInt()).isEqualTo(2);
        assertError(member.upload(originalPath + "/versions", UUID.randomUUID().toString(), memberCsrf,
                "notes.txt", second, meetingId, "ATTACHMENT"), 409, "VERSION_CONFLICT");

        String nextMeeting = team + "/meetings/" + nextId;
        assertError(member.write(nextMeeting + "/files/" + latestId, "PUT", memberCsrf, null), 403, "FORBIDDEN");
        String totals = "SELECT count(*) AS versions, sum(octet_length(content)) AS bytes FROM file_assets WHERE team_id = ?";
        UUID owningTeam = UUID.fromString(team.substring(team.lastIndexOf('/') + 1));
        var beforeLink = jdbc.queryForMap(totals, owningTeam);
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThat(leader.write(nextMeeting + "/files/" + latestId, "PUT", leadCsrf, null).statusCode()).isEqualTo(204);
            assertThat(jdbc.queryForMap(totals, owningTeam)).isEqualTo(beforeLink);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM meeting_file_versions WHERE meeting_id = ? AND file_id = ?",
                Long.class, UUID.fromString(nextId), UUID.fromString(latestId))).isEqualTo(1L);
        assertThat(json.readTree(member.get(files + "?meetingId=" + meetingId).body()).get("items"))
                .singleElement().satisfies(item -> assertThat(item.get("id").asString()).isEqualTo(originalId));
        assertThat(json.readTree(member.get(files + "?meetingId=" + nextId).body()).get("items"))
                .singleElement().satisfies(item -> assertThat(item.get("id").asString()).isEqualTo(latestId));
        assertThat(leader.get(originalPath + "/content").body()).isEqualTo("팀 파일 첫 원문");
        assertThat(leader.get(files + "/" + latestId + "/content").body()).isEqualTo("팀 파일 새 원문");
        assertThat(leader.conditional(files + "/" + latestId + "/content", tag).body()).isEqualTo("팀 파일 새 원문");

        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lCf0AAAAASUVORK5CYII=");
        assertThat(leader.upload(files, UUID.randomUUID().toString(), leadCsrf, "captured.png", png, nextId, "CAPTURE")
                .statusCode()).isEqualTo(201);
        assertThat(leader.write(files + "/" + latestId, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(leader.conditional(originalPath + "/content", tag), 404, "NOT_FOUND");
        assertError(member.get(originalPath + "/content"), 404, "NOT_FOUND");
        assertError(member.get(files + "/" + latestId + "/content"), 404, "NOT_FOUND");
        assertThat(json.readTree(member.get(team + "/history?kind=MATERIAL&q=notes.txt").body()).get("items")).isEmpty();
        assertThat(leader.write(team + "/members/" + membershipId(member, team, 1), "DELETE", leadCsrf, null)
                .statusCode()).isEqualTo(204);
        assertError(member.get(files + "?meetingId=" + nextId), 404, "NOT_FOUND");
        assertThat(member.get(privatePath + "/content").body()).isEqualTo("개인 원문");
        assertThat(member.write(privatePath, "DELETE", memberCsrf, null).statusCode()).isEqualTo(204);
        assertError(member.get(privatePath + "/content"), 404, "NOT_FOUND");
    }

    @Test
    void searchesOnlyTeamHistoryAndPublicMaterialKinds() throws Exception {
        var leader = signIn("history-leader", "검색 팀장");
        var outside = signIn("history-other", "외부 팀장");
        String leadCsrf = csrfToken(leader);
        String outsideCsrf = csrfToken(outside);
        String team = createTeamPath(leader, leadCsrf);
        String outsideTeam = createTeamPath(outside, outsideCsrf);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING.replace("첫 회차", "공유 검색 회차"));
        createMeetingPath(outside, outsideCsrf, outsideTeam, UNSCHEDULED_MEETING.replace("첫 회차", "공유 검색 타팀"));
        registerMaterial(leader, leadCsrf, meeting,
                "{\"title\":\"공유 검색 50%\",\"kind\":\"REFERENCE\",\"url\":\"https://example.org/original#section\"}");
        var revoked = registerMaterial(leader, leadCsrf, meeting,
                "{\"title\":\"공유 검색 철회\",\"kind\":\"REFERENCE\",\"url\":\"https://example.org/revoked\"}");
        registerMaterial(leader, leadCsrf, meeting,
                "{\"title\":\"공유 검색 결정\",\"kind\":\"DECISION\",\"url\":\"https://example.org/decision\"}");
        assertThat(leader.write(team + "/materials/" + revoked.get("id").asString(), "DELETE", leadCsrf, null).statusCode())
                .isEqualTo(204);
        var template = leader.postWithKey(team + "/templates", UUID.randomUUID().toString(), leadCsrf,
                "{\"title\":\"공유 검색 양식\",\"kind\":\"PRESENTATION\",\"body\":\"발표 순서\"}");
        assertThat(template.statusCode()).isEqualTo(201);
        String search = team + "/history?q=" + URLEncoder.encode("공유 검색", StandardCharsets.UTF_8);
        assertError(outside.get(search), 404, "NOT_FOUND");
        var all = leader.get(search);
        assertThat(all.statusCode()).isEqualTo(200);
        assertPrivateNoStore(all);
        assertThat(json.readTree(all.body()).get("items")).extracting(hit -> hit.get("kind").asString())
                .containsExactly("DECISION", "MATERIAL", "MEETING", "TEMPLATE");
        assertThat(all.body()).doesNotContain("타팀", "철회", "example.org");
        var filtered = json.readTree(leader.get(search + "&kind=DECISION").body()).get("items");
        assertThat(filtered).singleElement().satisfies(hit -> assertThat(hit.get("title").asString()).isEqualTo("공유 검색 결정"));
        assertThat(json.readTree(leader.get(team + "/history?q=%25").body()).get("items")).hasSize(1);
        var first = json.readTree(leader.get(search + "&limit=1").body());
        String cursor = URLEncoder.encode(first.get("nextCursor").asString(), StandardCharsets.UTF_8);
        assertThat(json.readTree(leader.get(search + "&limit=1&cursor=" + cursor).body()).get("items").get(0).get("kind").asString())
                .isEqualTo("MATERIAL");

        var savedDraft = leader.write(meeting + "/minutes/draft", "PUT", leadCsrf, """
                {"title":"공개 회의록","notes":"비공개 메모","decision":"게시된 결정 사항","expectedVersion":1,
                 "templateMaterialId":null,"assigneeMembershipId":null,"dueAt":null,"nextStartsAt":null}
                """);
        assertThat(savedDraft.statusCode()).isEqualTo(200);
        String decision = team + "/history?kind=DECISION&q=" + URLEncoder.encode("게시된 결정", StandardCharsets.UTF_8);
        assertThat(json.readTree(leader.get(decision).body()).get("items")).isEmpty();
        assertThat(leader.postWithKey(meeting + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "마무리 기록", List.of(), "")).statusCode()).isEqualTo(201);
        var reference = json.createObjectNode().put("draftId", json.readTree(savedDraft.body()).get("id").asString())
                .put("expectedDraftVersion", 2).put("notifyAbsent", false);
        assertThat(leader.postWithKey(meeting + "/minutes", UUID.randomUUID().toString(), leadCsrf,
                reference.toString()).statusCode()).isEqualTo(201);
        assertThat(json.readTree(leader.get(decision).body()).get("items")).singleElement()
                .satisfies(hit -> assertThat(hit.get("source").asString()).isEqualTo("MINUTES"));
        String memo = team + "/history?q=" + URLEncoder.encode("비공개 메모", StandardCharsets.UTF_8);
        assertThat(json.readTree(leader.get(memo).body()).get("items")).isEmpty();
    }

    @Test
    void usesSelectedTemplateAndFileVersionsAndRejectsWithdrawnAndForeignDraftSources() throws Exception {
        var leader = signIn("draft-source-leader", "준비 팀장");
        var author = signIn("draft-source-author", "스터디 작성자");
        var outsider = signIn("draft-source-outside", "외부인");
        String leadCsrf = csrfToken(leader);
        String authorCsrf = csrfToken(author);
        String outsideCsrf = csrfToken(outsider);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(author.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), authorCsrf)
                .statusCode()).isEqualTo(200);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String drafts = meeting + "/drafts";
        var template = postPlanner(leader, leadCsrf, team + "/templates", json.createObjectNode()
                .put("title", "스터디 진행 양식").put("kind", "STUDY_AGENDA").put("body", "첫 진행 양식 본문"));
        var original = registerMaterial(leader, leadCsrf, meeting, TEMPLATE_MATERIAL);
        var uploaded = author.upload("/api/files", UUID.randomUUID().toString(), authorCsrf, "reference.txt",
                "회차 참고 파일".getBytes(StandardCharsets.UTF_8), meetingId(meeting).toString(), "ATTACHMENT");
        assertThat(uploaded.statusCode()).isEqualTo(201);
        String fileId = json.readTree(uploaded.body()).get("id").asString();
        String materialId = original.get("id").asString();
        var request = json.createObjectNode().put("kind", "AGENDA").put("meetingPurpose", "STUDY").put("title", "분산 DB 읽기")
                .put("templateVersionId", template.get("latestVersionId").asString()).putNull("interview");
        request.putArray("sourceMaterialIds").add(materialId);
        request.putArray("sourceFileIds").add(fileId);
        var rejected = request.deepCopy();
        String outsideTeam = createTeamPath(outsider, outsideCsrf);
        String outsideMeeting = createMeetingPath(outsider, outsideCsrf, outsideTeam, UNSCHEDULED_MEETING);
        var outsideMaterial = registerMaterial(outsider, outsideCsrf, outsideMeeting, TEMPLATE_MATERIAL);
        rejected.putArray("sourceMaterialIds").add(outsideMaterial.get("id"));
        assertError(author.postWithKey(drafts, UUID.randomUUID().toString(), authorCsrf, rejected.toString()),
                404, "DRAFT_SOURCE_UNAVAILABLE");
        var ownFile = author.upload("/api/files", UUID.randomUUID().toString(), authorCsrf, "private.txt",
                "공개 범위 밖 파일".getBytes(StandardCharsets.UTF_8), null, "ATTACHMENT");
        assertThat(ownFile.statusCode()).isEqualTo(201);
        rejected = request.deepCopy();
        rejected.putArray("sourceFileIds").add(json.readTree(ownFile.body()).get("id"));
        assertError(author.postWithKey(drafts, UUID.randomUUID().toString(), authorCsrf, rejected.toString()),
                404, "DRAFT_SOURCE_UNAVAILABLE");

        String createKey = UUID.randomUUID().toString();
        var response = author.postWithKey(drafts, createKey, authorCsrf, request.toString());
        assertThat(response.statusCode()).isEqualTo(201);
        assertPrivateNoStore(response);
        var draft = json.readTree(response.body());
        String path = drafts + "/" + draft.get("id").asString();
        assertThat(draft.get("blocks").get(0).get("body").asString()).isEqualTo("첫 진행 양식 본문");
        assertThat(draft.get("blocks").get(1).get("title").asString()).isEqualTo("스터디 안건");
        assertThat(draft.get("sources")).hasSize(2);
        assertThat(draft.get("template").get("number").asInt()).isEqualTo(1);
        assertError(leader.get(path), 404, "NOT_FOUND");
        assertThat(json.readTree(leader.get(drafts).body()).get("items")).isEmpty();
        assertThat(author.postWithKey(drafts, createKey, authorCsrf, request.toString()).statusCode()).isEqualTo(200);

        postPlanner(leader, leadCsrf, team + "/templates/" + template.get("id").asString() + "/versions",
                json.createObjectNode().put("title", "스터디 진행 양식").put("body", "개정 양식 본문").put("expectedVersion", 1));
        String buildKey = UUID.randomUUID().toString();
        String firstVersion = "{\"expectedVersion\":1}";
        var rebuild = author.postWithKey(path + "/build", buildKey, authorCsrf, firstVersion);
        assertThat(rebuild.statusCode()).isEqualTo(200);
        var current = json.readTree(rebuild.body());
        assertThat(current.get("version").asInt()).isEqualTo(2);
        assertThat(current.get("blocks").get(0).get("body").asString()).isEqualTo("첫 진행 양식 본문");
        assertThat(json.readTree(author.postWithKey(path + "/build", buildKey, authorCsrf, firstVersion).body())).isEqualTo(current);
        assertError(author.write(path + "/share", "PUT", authorCsrf, firstVersion), 409, "VERSION_CONFLICT");
        assertThat(author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":2}").statusCode()).isEqualTo(200);
        assertThat(leader.get(path).body()).contains("첫 진행 양식 본문").doesNotContain("개정 양식 본문", "example.org");
        String openOriginal = team + "/materials/" + materialId + "/open";
        var redirect = author.get(openOriginal);
        assertThat(redirect.statusCode()).isEqualTo(303);
        assertPrivateNoStore(redirect);
        assertThat(redirect.headers().firstValue("Location")).contains(original.get("url").asString());
        assertError(outsider.get(openOriginal), 404, "NOT_FOUND");
        assertThat(leader.write(team + "/materials/" + materialId, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(author.get(openOriginal), 404, "NOT_FOUND");
        assertThat(leader.write("/api/files/" + fileId, "DELETE", leadCsrf, null).statusCode()).isEqualTo(204);
        assertError(author.get("/api/files/" + fileId + "/content"), 404, "NOT_FOUND");
        var shared = json.readTree(leader.get(path).body());
        assertThat(shared.get("sources")).isEmpty();
        assertThat(shared.get("sourceMaterialIds")).isEmpty();
        assertThat(shared.get("sourceFileIds")).isEmpty();
        assertError(author.postWithKey(drafts, UUID.randomUUID().toString(), authorCsrf, request.toString()),
                404, "DRAFT_SOURCE_UNAVAILABLE");
        var replacement = json.createObjectNode().put("title", "출처 없이 다시 정리한 문서").putNull("interview")
                .put("expectedVersion", 2).putNull("templateVersionId");
        replacement.set("blocks", current.get("blocks"));
        replacement.putArray("sourceMaterialIds");
        replacement.putArray("sourceFileIds");
        assertThat(author.write(path, "PUT", authorCsrf, replacement.toString()).statusCode()).isEqualTo(200);
        assertThat(author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":3}").statusCode()).isEqualTo(200);
        assertError(outsider.get(path), 404, "NOT_FOUND");
    }

    @Test
    void keepsUnapprovedInterviewInputsAndEditsPrivateForEveryDraftRole() throws Exception {
        var leader = signIn("draft-roles-leader", "준비 팀장");
        var author = signIn("draft-roles-author", "발표 작성자");
        String leadCsrf = csrfToken(leader);
        String authorCsrf = csrfToken(author);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(author.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), authorCsrf)
                .statusCode()).isEqualTo(200);
        String meeting = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String drafts = meeting + "/drafts";
        var agenda = postPlanner(author, authorCsrf, drafts, json.createObjectNode().put("title", "프로젝트 리뷰")
                .put("kind", "AGENDA").put("meetingPurpose", "PROJECT").putNull("templateVersionId")
                .putNull("interview").set("sourceMaterialIds", json.createArrayNode()));
        assertThat(agenda.get("blocks").get(0).get("title").asString()).isEqualTo("프로젝트 안건");
        for (String role : List.of("FACILITATOR", "PRESENTER")) {
            var interview = json.createObjectNode().put("role", role).put("topic", "결과를 검토해요")
                    .put("message", "검토 전 핵심 메시지").put("evidence", "승인하지 않은 인터뷰 근거");
            var create = json.createObjectNode().put("kind", "PRESENTATION").put("title", "역할별 결과 공유")
                    .put("meetingPurpose", "PROJECT").putNull("templateVersionId");
            create.putArray("sourceMaterialIds");
            create.set("interview", interview);
            var draft = postPlanner(author, authorCsrf, drafts, create);
            String path = drafts + "/" + draft.get("id").asString();
            assertThat(draft.get("role").asString()).isEqualTo(role);
            assertThat(draft.get("blocks")).hasSize(3);
            assertThat(draft.get("blocks").get(1).get("title").asString())
                    .isEqualTo(role.equals("FACILITATOR") ? "함께 볼 근거" : "발표 사례");
            assertThat(draft.get("blocks").get(0).get("speakerNotes").asString()).isNotBlank();
            assertThat(json.readTree(author.get(path).body()).get("interview")).isEqualTo(interview);
            var edited = json.createObjectNode().put("title", "검토한 발표 초안").put("expectedVersion", 1);
            edited.set("interview", interview);
            edited.putArray("blocks").addObject().put("title", "승인할 슬라이드").put("body", "공유할 발표 본문")
                    .put("speakerNotes", "편집한 발표 노트");
            assertError(leader.write(path, "PUT", leadCsrf, edited.toString()), 404, "NOT_FOUND");
            assertThat(author.write(path, "PUT", authorCsrf, edited.toString()).statusCode()).isEqualTo(200);
            assertError(author.write(path, "PUT", authorCsrf, edited.toString()), 409, "VERSION_CONFLICT");
            assertError(leader.write(path + "/share", "PUT", leadCsrf, "{\"expectedVersion\":2}"), 404, "NOT_FOUND");
            var approved = author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":2}");
            assertThat(approved.statusCode()).isEqualTo(200);
            var visible = json.readTree(leader.get(path).body());
            assertThat(visible.get("interview").isNull()).isTrue();
            assertThat(visible.get("role").asString()).isEqualTo(role);
            assertThat(visible.get("blocks").get(0).get("speakerNotes").asString()).isEqualTo("편집한 발표 노트");
            assertThat(visible.toString()).doesNotContain("승인하지 않은 인터뷰 근거", "검토 전 핵심 메시지");

            edited.put("title", "아직 공유하지 않은 후속 편집").put("expectedVersion", 2);
            assertThat(author.write(path, "PUT", authorCsrf, edited.toString()).statusCode()).isEqualTo(200);
            assertThat(json.readTree(leader.get(path).body())).isEqualTo(visible);
            assertThat(json.readTree(author.get(path + "?view=TEAM").body())).isEqualTo(visible);
            assertThat(json.readTree(author.get(path).body()).get("title").asString()).isEqualTo("아직 공유하지 않은 후속 편집");
            var retry = author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":2}");
            assertThat(json.readTree(retry.body())).isEqualTo(visible);
            assertThat(author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":3}").statusCode()).isEqualTo(200);
            assertError(author.write(path + "/share", "PUT", authorCsrf, "{\"expectedVersion\":2}"), 409, "VERSION_CONFLICT");
        }
        assertThat(json.readTree(leader.get(drafts).body()).get("items")).hasSize(2);
        assertThat(leader.write(team + "/members/" + membershipId(author, team, 1), "DELETE", leadCsrf, null)
                .statusCode()).isEqualTo(204);
        assertError(author.get(drafts), 404, "NOT_FOUND");
    }

    @Test
    void nativeScreenLeaseKeepsOnlyItsCurrentPublicationAlive() throws Exception {
        var leader = signIn("native-lease-leader", "모바일 발표자");
        var member = signIn("native-lease-member", "PC 참가자");
        String a = csrfToken(leader), b = csrfToken(member);
        String team = createTeamPath(leader, a);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b).statusCode()).isEqualTo(200);
        String room = createMeetingPath(leader, a, team, UNSCHEDULED_MEETING);
        String media = room + "/media-session";
        String first = json.readTree(leader.postWithKey(media, UUID.randomUUID().toString(), a, null).body()).get("selfId").asString();
        String second = json.readTree(member.postWithKey(media, UUID.randomUUID().toString(), b, null).body()).get("selfId").asString();
        String publish = media + "/" + first + "/native-screen";
        assertError(member.write(publish, "POST", b, null), 404, "NOT_FOUND");
        assertError(leader.write(publish, "POST", null, null), 403, "CSRF_INVALID");
        String grant = json.readTree(leader.write(publish, "POST", a, null).body()).get("grant").asString();
        String otherGrant = json.readTree(member.write(media + "/" + second + "/native-screen", "POST", b, null)
                .body()).get("grant").asString();
        assertError(leader.write("/api/native-screen/lease", "POST", a, null), 401, "AUTH_REQUIRED");
        try (var device = HttpClient.newHttpClient()) {
            jdbc.update("UPDATE meeting_media_peers SET expires_at = clock_timestamp() + interval '5 seconds' WHERE id = ?",
                    UUID.fromString(first));
            var renewed = nativeLease(device, grant, false);
            assertThat(renewed.statusCode()).isEqualTo(200);
            assertThat(json.readTree(renewed.body()).get(0).asString()).isEqualTo(second);
            assertThat(jdbc.queryForObject("SELECT expires_at > clock_timestamp() + interval '15 seconds' FROM meeting_media_peers WHERE id = ?",
                    Boolean.class, UUID.fromString(first))).isTrue();
            assertThat(nativeLease(device, grant, true).statusCode()).isEqualTo(200);
            assertThat(nativeLease(device, otherGrant, false).statusCode()).isEqualTo(200);
            String replacement = json.readTree(leader.write(publish, "POST", a, null).body()).get("grant").asString();
            assertThat(nativeLease(device, grant, true).statusCode()).isEqualTo(404);
            assertThat(nativeLease(device, replacement, false).statusCode()).isEqualTo(200);
            assertThat(leader.write(room + "/cancel", "POST", a, versionWrite(1)).statusCode()).isEqualTo(200);
            assertThat(nativeLease(device, replacement, false).statusCode()).isEqualTo(404);
            assertThat(nativeLease(device, otherGrant, false).statusCode()).isEqualTo(404);
        }
    }

    private HttpResponse<String> nativeLease(HttpClient device, String grant, boolean stop) throws Exception {
        var request = HttpRequest.newBuilder(app("/api/native-screen/lease?stop=" + stop))
                .header("Authorization", "Bearer " + grant).POST(HttpRequest.BodyPublishers.noBody()).build();
        return device.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void arbitratesConcurrentScreenPublicationAndScopesMediaSignalsToLiveSessions() throws Exception {
        var leader = signIn("media-grant-a", "통화 팀장");
        var member = signIn("media-grant-b", "통화 멤버");
        var secondLogin = signIn("media-grant-a", "통화 팀장");
        String a = csrfToken(leader), b = csrfToken(member);
        String team = createTeamPath(leader, a);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", a).token(), b).statusCode()).isEqualTo(200);
        String room = createMeetingPath(leader, a, team, UNSCHEDULED_MEETING);
        String media = room + "/media-session";
        String key = UUID.randomUUID().toString();
        assertError(leader.postWithKey(media, key, null, null), 403, "CSRF_INVALID");
        String first = json.readTree(leader.postWithKey(media, key, a, null).body()).get("selfId").asString();
        String second = json.readTree(member.postWithKey(media, key, b, null).body()).get("selfId").asString();
        assertThat(first).isNotEqualTo(second);
        String firstPath = media + "/" + first, secondPath = media + "/" + second;
        var retried = json.readTree(leader.postWithKey(media, key, a, null).body());
        assertThat(retried.path("selfId").asString()).isEqualTo(first);
        assertThat(retried.path("peers").size()).isEqualTo(2);
        assertError(secondLogin.write(firstPath + "/sync", "POST", csrfToken(secondLogin), null), 404, "NOT_FOUND");

        String startScreen = "{\"enabled\":true}";
        var firstClaim = leader.writeAsync(firstPath + "/sources/SCREEN", "PUT", a, startScreen);
        var secondClaim = member.writeAsync(secondPath + "/sources/SCREEN", "PUT", b, startScreen);
        assertThat(List.of(firstClaim.join().statusCode(), secondClaim.join().statusCode())).containsExactly(204, 204);
        String otherCsrf = csrfToken(secondLogin);
        String otherId = json.readTree(secondLogin.postWithKey(media, key, otherCsrf, null).body()).get("selfId").asString();
        String otherPublish = media + "/" + otherId + "/sources/SCREEN";
        assertError(secondLogin.write(otherPublish, "PUT", otherCsrf, startScreen), 409, "SCREEN_IN_USE");
        String type = first.compareTo(second) < 0 ? "offer" : "answer";
        String description = json.createObjectNode().put("type", type).put("sdp", "v=0\r\n").toString();
        String signal = firstPath + "/signals/" + second;
        assertThat(leader.write(signal, "PUT", a, description).statusCode()).isEqualTo(204);
        assertThat(leader.write(signal, "PUT", a, description).statusCode()).isEqualTo(204);
        var inbox = json.readTree(member.write(secondPath + "/sync", "POST", b, null).body()).path("signals");
        assertThat(inbox.size()).isEqualTo(1);
        long cursor = inbox.get(0).path("sequence").asLong();
        assertThat(json.readTree(member.write(secondPath + "/sync?after=" + cursor, "POST", b, null).body())
                .path("signals").size()).isZero();
        assertThat(json.readTree(leader.write(firstPath + "/sync", "POST", a, null).body()).path("signals").size()).isZero();

        jdbc.update("UPDATE meeting_media_peers SET expires_at = CURRENT_TIMESTAMP - interval '1 second' WHERE id = ?",
                UUID.fromString(first));
        assertError(leader.write(firstPath + "/sync", "POST", a, null), 404, "NOT_FOUND");
        assertThat(secondLogin.write(otherPublish, "PUT", otherCsrf, startScreen).statusCode()).isEqualTo(204);
        assertThat(leader.write(room + "/cancel", "POST", a, versionWrite(1)).statusCode()).isEqualTo(200);
        assertError(member.postWithKey(media, UUID.randomUUID().toString(), b, null), 404, "NOT_FOUND");
    }

    @Test
    @Timeout(60)
    void synchronizesVersionedStageAndDropsConnectedMembersOnRevocation() throws Exception {
        var leader = signIn("live-stage-leader", "발표 팀장");
        var member = signIn("live-stage-member", "발표 참가자");
        var outsider = signIn("live-stage-outsider", "다른 팀 참가자");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String room = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String stage = room + "/stage";
        String stream = room + "/events";
        var presentation = json.createObjectNode().put("kind", "PRESENTATION").put("title", "검증 발표")
                .put("meetingPurpose", "PROJECT").putNull("templateVersionId");
        presentation.putArray("sourceMaterialIds");
        var interview = presentation.putObject("interview").put("role", "PRESENTER").put("topic", "공유 주제")
                .put("message", "공유 요점").put("evidence", "검토할 근거");
        var draft = postPlanner(leader, leadCsrf, room + "/drafts", presentation);
        String draftId = draft.get("id").asString();
        String draftPath = room + "/drafts/" + draftId;
        var change = json.createObjectNode().put("status", "LIVE").put("mode", "SLIDES")
                .put("materialId", draftId).put("materialVersion", 1).put("slideIndex", 1).put("expectedVersion", 1);
        assertError(leader.write(stage, "PUT", leadCsrf, change.toString()), 404, "NOT_FOUND");
        assertThat(member.write(stage, "PUT", memberCsrf, change.toString()).statusCode()).isEqualTo(403);
        assertError(outsider.get(stage), 404, "NOT_FOUND");

        var events = member.eventStream(stream);
        assertThat(events.statusCode()).isEqualTo(200);
        assertThat(events.headers().firstValue("Content-Type").orElseThrow()).startsWith("text/event-stream");
        try (var reader = new BufferedReader(new InputStreamReader(events.body(), StandardCharsets.UTF_8))) {
            awaitEvent(reader, "ready");
            assertThat(leader.write(draftPath + "/share", "PUT", leadCsrf, versionWrite(1)).statusCode()).isEqualTo(200);
            assertThat(awaitEvent(reader, "change")).contains("DRAFT");
            assertThat(leader.write(stage, "PUT", leadCsrf, change.toString()).statusCode()).isEqualTo(200);
            assertThat(awaitEvent(reader, "change")).contains("STAGE");
            var today = json.readTree(member.get("/api/today/live-stages").body()).get("items");
            assertThat(today).hasSize(1);
            assertThat(today.get(0).get("stage").get("materialId").asString()).isEqualTo(draftId);
            assertThat(json.readTree(outsider.get("/api/today/live-stages").body()).get("items")).isEmpty();

            var updated = json.createObjectNode().put("title", "새 공유 버전").put("expectedVersion", 1);
            updated.set("interview", interview);
            updated.putArray("blocks").addObject().put("title", "교체 슬라이드").put("body", "교체 본문").putNull("speakerNotes");
            assertThat(leader.write(draftPath, "PUT", leadCsrf, updated.toString()).statusCode()).isEqualTo(200);
            assertThat(leader.write(draftPath + "/share", "PUT", leadCsrf, versionWrite(2)).statusCode()).isEqualTo(200);
            assertThat(awaitEvent(reader, "change")).contains("DRAFT");
            change.put("slideIndex", 2).put("mode", "DISCUSSION");
            assertError(leader.write(stage, "PUT", leadCsrf, change.toString()), 409, "VERSION_CONFLICT");
            assertThat(leader.write(stage, "PUT", leadCsrf, change.put("expectedVersion", 2).toString()).statusCode()).isEqualTo(200);
            assertThat(awaitEvent(reader, "change")).contains("STAGE");
            var current = json.readTree(member.get(stage).body());
            assertThat(current.get("materialVersion").asInt()).isEqualTo(1);
            assertThat(current.get("slideIndex").asInt()).isEqualTo(2);
            assertThat(current.get("slide").get("title").asString()).isEqualTo("발표 사례");
            assertThat(current.get("mode").asString()).isEqualTo("DISCUSSION");
            var slideAnchor = meetingAnchor("SLIDE").put("referenceId", draftId).put("sourceVersion", 1).put("pageOrSlide", 2);
            var slideInput = json.createObjectNode().put("kind", "QUESTION").put("body", "이전 공유본 두 번째 슬라이드의 질문");
            slideInput.set("anchor", slideAnchor);
            assertThat(postPlanner(member, memberCsrf, room + "/feedback", slideInput).get("anchor")).isEqualTo(slideAnchor);
            assertThat(awaitEvent(reader, "change")).contains("FEEDBACK");
            var finished = leader.postWithKey(room + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                    finalizationWrite(1, "발표 마무리", List.of(), ""));
            assertThat(finished.statusCode()).isEqualTo(201);
            assertThat(awaitEvent(reader, "change")).contains("STAGE");
            assertThat(json.readTree(member.get(stage).body()).get("status").asString()).isEqualTo("ENDED");
            assertThat(json.readTree(member.get("/api/today/live-stages").body()).get("items")).isEmpty();
            String next = team + "/meetings/" + json.readTree(finished.body()).get("nextMeeting").get("id").asString();
            assertError(member.postWithKey(next + "/feedback", UUID.randomUUID().toString(), memberCsrf, slideInput.toString()),
                    404, "NOT_FOUND");

            assertThat(leader.write(team + "/members/" + membershipId(member, team, 1), "DELETE", leadCsrf, null)
                    .statusCode()).isEqualTo(204);
            postPlanner(leader, leadCsrf, room + "/chat", json.createObjectNode().put("body", "탈퇴 이후 채팅"));
            awaitEvent(reader, "access-ended");
            assertThat(reader.readLine()).isNull();
            assertError(member.get(stream), 404, "NOT_FOUND");
            assertError(member.get(room + "/chat"), 404, "NOT_FOUND");
            assertThat(json.readTree(member.get("/api/today/live-stages").body()).get("items")).isEmpty();
        }

        var hostStream = leader.eventStream(stream);
        assertThat(hostStream.statusCode()).isEqualTo(200);
        try (var reader = new BufferedReader(new InputStreamReader(hostStream.body(), StandardCharsets.UTF_8))) {
            awaitEvent(reader, "ready");
            assertThat(leader.postLogout(leadCsrf).statusCode()).isEqualTo(204);
            awaitEvent(reader, "access-ended");
            assertThat(reader.readLine()).isNull();
            assertError(leader.get(stream), 401, "AUTH_REQUIRED");
        }
    }

    @Test
    void preservesFeedbackOriginsAndMovesDuplicateOpinionsOncePerDestination() throws Exception {
        var leader = signIn("live-feedback-leader", "피드백 팀장");
        var member = signIn("live-feedback-member", "의견 작성자");
        String leadCsrf = csrfToken(leader);
        String memberCsrf = csrfToken(member);
        String team = createTeamPath(leader, leadCsrf);
        assertThat(member.acceptInvitation(issue(leader, team + "/invitations", leadCsrf).token(), memberCsrf)
                .statusCode()).isEqualTo(200);
        String room = createMeetingPath(leader, leadCsrf, team, UNSCHEDULED_MEETING);
        String meetingId = room.substring(room.lastIndexOf('/') + 1);
        String feedback = room + "/feedback";
        var material = registerMaterial(leader, leadCsrf, room, TEMPLATE_MATERIAL);
        byte[] png = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+lCf0AAAAASUVORK5CYII=");
        var upload = member.upload("/api/files", UUID.randomUUID().toString(), memberCsrf, "capture.png", png, meetingId, "CAPTURE");
        assertThat(upload.statusCode()).isEqualTo(201);
        var capture = json.readTree(upload.body());
        var documentAnchor = meetingAnchor("DOCUMENT").put("referenceId", material.get("id").asString())
                .put("sourceVersion", 1).put("pageOrSlide", 2).put("paragraph", "실험 조건");
        var captureAnchor = meetingAnchor("CAPTURE").put("referenceId", capture.get("rootFileId").asString())
                .put("versionId", capture.get("id").asString()).put("sourceVersion", 1).put("x", 0.25).put("y", 0.5);
        var wholeAnchor = meetingAnchor("MEETING");
        String body = "비교 조건을 추가해 주세요.";
        var saved = new java.util.ArrayList<JsonNode>();
        for (var anchor : List.of(documentAnchor, captureAnchor, wholeAnchor)) {
            var input = json.createObjectNode().put("kind", "FEEDBACK").put("body", " " + body + " ");
            input.set("anchor", anchor);
            var item = postPlanner(member, memberCsrf, feedback, input);
            assertThat(item.get("anchor")).isEqualTo(anchor);
            assertThat(item.get("body").asString()).isEqualTo(body);
            saved.add(item);
        }
        String firstFeedback = feedback + "/" + saved.getFirst().get("id").asString();
        var resolved = leader.write(firstFeedback, "PATCH", leadCsrf, "{\"status\":\"RESOLVED\",\"expectedVersion\":1}");
        assertThat(resolved.statusCode()).isEqualTo(200);
        assertThat(json.readTree(resolved.body()).get("anchor")).isEqualTo(saved.getFirst().get("anchor"));
        assertError(member.write(firstFeedback, "PATCH", memberCsrf, "{\"status\":\"OPEN\",\"expectedVersion\":1}"),
                409, "VERSION_CONFLICT");
        var page = json.readTree(member.get(feedback + "?limit=2").body());
        assertThat(page.get("items")).hasSize(2);
        assertThat(json.readTree(member.get(feedback + "?cursor=" + page.get("nextCursor").asString()).body()).get("items"))
                .hasSize(1);

        String chat = room + "/chat";
        String key = UUID.randomUUID().toString();
        var message = member.postWithKey(chat, key, memberCsrf, "{\"body\":\"공지에 쓸 회차 메시지\"}");
        assertThat(message.statusCode()).isEqualTo(201);
        assertThat(member.postWithKey(chat, key, memberCsrf, "{\"body\":\"공지에 쓸 회차 메시지\"}").statusCode()).isEqualTo(200);
        var choice = json.createObjectNode().set("messageId", json.readTree(message.body()).get("id"));
        assertThat(member.write(chat + "/notice-source", "PUT", memberCsrf, choice.toString()).statusCode()).isEqualTo(403);
        assertThat(leader.write(chat + "/notice-source", "PUT", leadCsrf, choice.toString()).statusCode()).isEqualTo(200);
        assertThat(json.readTree(leader.get(chat + "/notice-source").body()).get("message")).isEqualTo(json.readTree(message.body()));

        var finalized = leader.postWithKey(room + "/finalize", UUID.randomUUID().toString(), leadCsrf,
                finalizationWrite(1, "피드백 후속 회차", List.of(), ""));
        assertThat(finalized.statusCode()).isEqualTo(201);
        String nextId = json.readTree(finalized.body()).get("nextMeeting").get("id").asString();
        String next = team + "/meetings/" + nextId;
        String transfers = room + "/feedback-transfers";
        var input = json.createObjectNode().put("target", "NEXT_AGENDA").put("targetMeetingId", nextId);
        var ids = input.putArray("feedbackIds");
        saved.forEach(item -> ids.add(item.get("id")));
        assertThat(member.postWithKey(transfers, UUID.randomUUID().toString(), memberCsrf, input.toString()).statusCode())
                .isEqualTo(403);
        var agenda = postPlanner(leader, leadCsrf, transfers, input);
        assertThat(agenda.get("createdIds")).hasSize(1);
        assertThat(json.readTree(member.get(next + "/followup-agenda").body()).get("items").get(0).get("body").asString())
                .isEqualTo(body);
        var replay = leader.postWithKey(transfers, UUID.randomUUID().toString(), leadCsrf, input.toString());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(json.readTree(replay.body())).isEqualTo(agenda);
        assertError(leader.postWithKey(transfers, UUID.randomUUID().toString(), leadCsrf,
                input.deepCopy().put("targetMeetingId", meetingId).toString()), 404, "NOT_FOUND");
        var preparation = postPlanner(leader, leadCsrf, transfers, input.put("target", "NEXT_PREPARATION"));
        assertThat(member.get(next).body()).contains(preparation.get("createdIds").get(0).asString(), body);
        var personal = postPlanner(member, memberCsrf, transfers, input.put("target", "MY_TASK").putNull("targetMeetingId"));
        String taskId = personal.get("createdIds").get(0).asString();
        assertThat(member.get("/api/today").body()).contains(taskId, body);
        assertThat(member.get(transfers).body()).contains(taskId, "\"sourceVersion\":2");
        assertThat(leader.get(transfers).body()).doesNotContain(taskId);
        assertThat(leader.get("/api/today").body()).doesNotContain(taskId);
    }

    private ObjectNode meetingAnchor(String kind) {
        return json.createObjectNode().put("kind", kind).putNull("referenceId").putNull("versionId").putNull("sourceVersion")
                .putNull("pageOrSlide").putNull("paragraph").putNull("x").putNull("y");
    }

    private static String awaitEvent(BufferedReader reader, String name) throws IOException {
        String line;
        while ((line = reader.readLine()) != null && (line.isEmpty() || line.startsWith(":") || line.startsWith("id:"))) {
            // Ignore heartbeat comments and event IDs.
        }
        assertThat(line).isEqualTo("event:" + name);
        String data = reader.readLine();
        assertThat(data).startsWith("data:");
        assertThat(reader.readLine()).isEmpty();
        return data;
    }

    private JsonNode postPlanner(Browser owner, String csrf, String path, ObjectNode body) throws Exception {
        var response = owner.postWithKey(path, UUID.randomUUID().toString(), csrf, body.toString());
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body());
    }

    @org.junit.jupiter.api.io.TempDir
    static java.nio.file.Path incidentSpool;

    @org.springframework.test.context.DynamicPropertySource
    static void isolateSpool(org.springframework.test.context.DynamicPropertyRegistry properties) {
        properties.add("shareroom.incident.spool", () -> incidentSpool.toString());
    }

    @Test
    void meetingWriteFailureCanBeTracedAndRecoveredWithoutExposingOtherAccounts() throws Exception {
        var owner = signIn("failure-owner", "저장 사용자");
        var operator = signIn("failure-operator", "장애 담당자");
        String csrf = csrfToken(owner);
        String meetings = createTeamPath(owner, csrf) + "/meetings";
        String body = UNSCHEDULED_MEETING.replace("첫 회차", "baseline-failed-write");
        jdbc.update("INSERT INTO incident_operators(account_id) VALUES (?)", accountId(operator));
        jdbc.execute("ALTER TABLE meetings ADD CONSTRAINT test_failed_meeting CHECK (title <> 'baseline-failed-write') NOT VALID");
        String reference;
        try {
            var failure = owner.write(meetings, "POST", csrf, body);
            assertError(failure, 500, "SERVER_ERROR");
            reference = json.readTree(failure.body()).get("requestId").asString();
            assertThat(failure.headers().firstValue("X-Meeting-Failure-Reference")).contains(reference);
            assertThat(owner.get("/actuator/health").statusCode()).isEqualTo(200);
            com.oneul.shareroom.RecoveryDrill.mark("meeting health 200 and user received reference on 500");
            var second = owner.write(meetings, "POST", csrf, body);
            assertError(second, 500, "SERVER_ERROR");
            assertThat(json.readTree(second.body()).get("requestId").asString()).isNotEqualTo(reference);
        } finally {
            jdbc.execute("ALTER TABLE meetings DROP CONSTRAINT test_failed_meeting");
        }
        String mine = "/api/support/meeting-failures/" + reference;
        String lookup = "/api/operator/incidents/by-request/" + reference;
        var deadline = Instant.now().plusSeconds(15);
        while (owner.get(mine).statusCode() == 404 && Instant.now().isBefore(deadline)) Thread.sleep(100);
        var receipt = owner.get(mine);
        assertThat(receipt.statusCode()).isEqualTo(200);
        assertThat(json.readTree(receipt.body()).get("recovered").asBoolean()).isFalse();
        assertError(operator.get(mine), 404, "NOT_FOUND");
        assertError(owner.get(lookup), 403, "FORBIDDEN");
        var detail = operator.get(lookup);
        assertThat(detail.statusCode()).isEqualTo(200);
        String id = json.readTree(detail.body()).get("incident").get("id").asString();
        com.oneul.shareroom.RecoveryDrill.mark("meeting operator found incident by reference");
        var recovered = operator.write("/api/operator/incidents/" + id + "/recovered", "PUT", csrfToken(operator), "{}");
        assertThat(recovered.statusCode()).isEqualTo(200);
        assertThat(json.readTree(owner.get(mine).body()).get("recovered").asBoolean()).isTrue();
        var replay = incidentSpool.resolve("LOCAL").resolve(Instant.now().toEpochMilli() + "_" + accountId(owner) + "_" + reference + ".pending");
        java.nio.file.Files.createFile(replay);
        var retryDeadline = Instant.now().plusSeconds(10);
        while (java.nio.file.Files.exists(replay) && Instant.now().isBefore(retryDeadline)) Thread.sleep(100);
        assertThat(replay).doesNotExist();
        assertThat(json.readTree(operator.get(lookup).body()).get("incident").get("id").asString()).isEqualTo(id);
        assertThat(owner.write(meetings, "POST", csrf, body).statusCode()).isEqualTo(201);
        com.oneul.shareroom.RecoveryDrill.mark("meeting user save resumed HTTP 201");
    }

    @Test
    void pagesUnplannedTasksByCompletionCreationAndIdWithinEachAccount() throws Exception {
        var browser = signIn("unplanned-pages", "목록 사용자");
        UUID owner = accountId(browser);
        jdbc.update("""
                INSERT INTO personal_tasks(id,owner_id,title,created_at,completed_at)
                SELECT md5('page-' || n)::uuid, ?, 'task ' || n, timestamptz '2026-01-01 00:00Z',
                       CASE WHEN n % 3 = 0 THEN now() END FROM generate_series(1,47) n
                """, owner);
        var legacy = readToday(browser);
        var first = json.readTree(browser.get("/api/today?pagedUnplanned=true").body());
        assertThat(first.get("progress")).isEqualTo(legacy.get("progress"));
        assertThat(first.get("unplannedTasks").size()).isEqualTo(20);
        var all = json.createArrayNode();
        first.get("unplannedTasks").forEach(all::add);
        String cursor = first.get("unplannedNextCursor").asString();
        var outsider = signIn("unplanned-outsider", "외부 사용자");
        String next = "/api/today/unplanned?cursor=" + java.net.URLEncoder.encode(cursor, StandardCharsets.UTF_8);
        assertThat(json.readTree(outsider.get(next).body()).get("items")).isEmpty();
        var second = json.readTree(browser.get(next).body());
        second.get("items").forEach(all::add);
        String last = "/api/today/unplanned?cursor=" + java.net.URLEncoder.encode(second.get("nextCursor").asString(), StandardCharsets.UTF_8);
        var third = json.readTree(browser.get(last).body());
        third.get("items").forEach(all::add);
        assertThat(third.get("nextCursor").isNull()).isTrue();
        assertThat(all).isEqualTo(legacy.get("unplannedTasks"));
        // Deleting an anchor does not invalidate a keyset cursor.
        jdbc.update("UPDATE personal_tasks SET deleted_at=now() WHERE id=?", UUID.fromString(first.get("unplannedTasks").get(19).get("id").asString()));
        assertThat(json.readTree(browser.get(next).body()).get("items")).isEqualTo(second.get("items"));
        assertError(browser.get("/api/today/unplanned?cursor=invalid"), 400, "VALIDATION_FAILED");
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="SHAREROOM_TODAY_PAGES", matches="1")
    void measureLegacyAndPagedTodayOverHttp() throws Exception {
        for (int rows : new int[]{100, 10000}) {
            var browser = signIn("page-bench-" + rows, "측정 계정");
            jdbc.update("""
                    INSERT INTO personal_tasks(id,owner_id,title,memo,created_at)
                    SELECT md5('page-bench-' || ?::text || '-' || n)::uuid,?, 'task ' || n,repeat('x',80),
                         timestamptz '2026-01-01 00:00:00Z' + n * interval '1 second' FROM generate_series(1,?) n
                    """,rows,accountId(browser),rows);
            jdbc.execute("ANALYZE personal_tasks");
            var first = json.readTree(browser.get("/api/today?pagedUnplanned=true").body());
            UnplannedComparison.measure(jdbc,accountId(browser),rows);
            String next = "/api/today/unplanned?cursor=" + java.net.URLEncoder.encode(first.get("unplannedNextCursor").asString(), StandardCharsets.UTF_8);
            for (String path : List.of("/api/today", "/api/today?pagedUnplanned=true", next)) {
                var samples = new long[30];
                int bytes = 0;
                for (int i=-3; i<samples.length; i++) {
                    long start = System.nanoTime();
                    var response = browser.get(path);
                    long nanos = System.nanoTime()-start;
                    assertThat(response.statusCode()).isEqualTo(200);
                    if(i>=0) { samples[i]=nanos; bytes=response.body().getBytes(StandardCharsets.UTF_8).length; }
                }
                java.util.Arrays.sort(samples);
                System.out.printf(java.util.Locale.ROOT,"PAGE rows=%d route=%s p95_ms=%.3f bytes=%d n=30%n",
                        rows,path.equals(next)?"next":path,samples[28]/1e6,bytes);
            }
        }
    }

    private JsonNode readToday(Browser owner) throws Exception {
        var response = owner.get("/api/today");
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        var today = json.readTree(response.body());
        assertThat(today.get("timeZone").asString()).isEqualTo("Asia/Seoul");
        return today;
    }

    private ObjectNode seedPersonalTask(UUID owner, JsonNode preparation, String title, String completed, String memo) {
        var id = UUID.randomUUID();
        var planned = LocalDate.parse("2029-12-31");
        var capturedDate = jdbc.queryForObject("""
                INSERT INTO personal_tasks (id, owner_id, preparation_id, title, planned_date, completed_at, memo, version)
                VALUES (?, ?, ?, ?, ?, ?, ?, 3)
                RETURNING (created_at AT TIME ZONE 'Asia/Seoul')::date
                """, LocalDate.class, id, owner, UUID.fromString(preparation.get("id").asString()), title, planned,
                completed == null ? null : Timestamp.from(Instant.parse(completed)), memo);
        return json.createObjectNode().put("id", id.toString()).put("title", title).put("plannedDate", planned.toString())
                .put("capturedDate", capturedDate.toString())
                .put("completedAt", completed).put("memo", memo).put("version", 3).putNull("source").putNull("dueAt");
    }

    private ObjectNode withTaskSource(ObjectNode task, JsonNode meeting, JsonNode preparation, String dueAt) {
        var expected = task.deepCopy().put("dueAt", dueAt);
        expected.set("source", json.createObjectNode().set("teamId", meeting.get("teamId"))
                .set("meetingId", meeting.get("id")).set("preparationId", preparation.get("id"))
                .set("meetingStatus", meeting.get("status")));
        return expected;
    }

    private ObjectNode todayMeeting(JsonNode meeting) {
        return json.createObjectNode().set("id", meeting.get("id")).set("teamId", meeting.get("teamId"))
                .set("title", meeting.get("title")).set("startsAt", meeting.get("startsAt"));
    }

    private JsonNode registerMaterial(Browser actor, String csrf, String meetingPath, String body) throws Exception {
        var response = actor.postWithKey(meetingPath + "/materials", UUID.randomUUID().toString(), csrf, body);
        assertThat(response.statusCode()).isEqualTo(201);
        return json.readTree(response.body());
    }

    private String finalizationWrite(int version, String summary, List<String> materials, String preparations) {
        return """
                {"expectedVersion":%d,"summary":%s,
                 "nextMeeting":{"title":"다음 회차","startsAt":null,"callUrl":null,
                 "preparations":[%s],"materialIds":%s}}
                """.formatted(version, json.writeValueAsString(summary), preparations, json.writeValueAsString(materials));
    }

    private String createMeetingPath(Browser leader, String csrf, String teamPath, String body) throws Exception {
        String path = teamPath + "/meetings";
        var response = leader.write(path, "POST", csrf, body);
        assertThat(response.statusCode()).isEqualTo(201);
        return path + "/" + json.readTree(response.body()).get("id").asString();
    }

    private JsonNode updateSchedule(Browser leader, String csrf, String detailPath, String body) throws Exception {
        var response = leader.write(detailPath + "/schedule", "PUT", csrf, body);
        assertThat(response.statusCode()).isEqualTo(200);
        assertPrivateNoStore(response);
        return json.readTree(response.body());
    }

    private String scheduleWrite(String startsAt, String callUrl, int version) {
        return json.createObjectNode().put("startsAt", startsAt).put("callUrl", callUrl)
                .put("expectedVersion", version).toString();
    }

    private static String versionWrite(int version) {
        return "{\"expectedVersion\":" + version + "}";
    }

    private int scheduleRevision(String meetingId) {
        return jdbc.queryForObject("SELECT schedule_revision FROM meetings WHERE id = ?", Integer.class,
                UUID.fromString(meetingId));
    }

    private static String withPreparations(String preparations) {
        return UNSCHEDULED_MEETING.replace("[]", "[" + preparations + "]");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "SHAREROOM_TEAM_BROWSER_SMOKE", matches = ".+")
    void runsTeamAcceptanceInChromeWithMockOidcAndPostgres() throws Exception {
        var expiry = provider.server.createContext("/browser-fixture/expire", request -> {
            if (!request.getRequestMethod().equals("POST")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            var query = request.getRequestURI().getRawQuery();
            int changed = switch (formValue(query, "kind")) {
                case "invitation" -> jdbc.update("UPDATE invitations SET expires_at = ? WHERE id = ?",
                        java.sql.Timestamp.from(clock.instant().minusSeconds(1)), UUID.fromString(formValue(query, "id")));
                case "session" -> jdbc.update("""
                        UPDATE spring_session SET last_access_time = 0, expiry_time = 0
                        WHERE principal_name IN (SELECT CAST(id AS text) FROM accounts
                            WHERE oidc_issuer = ? AND oidc_subject = ?)
                        """, provider.origin(), "browser-team-" + formValue(query, "id"));
                default -> 0;
            };
            MockOidcProvider.respond(request, changed == 1 ? 200 : 404, "{}");
        });
        LocalDate fixtureDate = LocalDate.now(SEOUL);
        var browserClock = provider.server.createContext("/browser-fixture/clock", request -> {
            if (!request.getRequestMethod().equals("POST")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            switch (formValue(request.getRequestURI().getRawQuery(), "day")) {
                case "issue", "before", "exact", "after" -> {
                    long seconds = switch (formValue(request.getRequestURI().getRawQuery(), "day")) {
                        case "issue" -> -86400;
                        case "before" -> -2;
                        case "after" -> 2;
                        default -> 0;
                    };
                    Instant app = Instant.parse("2028-02-28T15:00:00Z").plusSeconds(seconds);
                    when(clock.instant()).thenReturn(app);
                    var before = Instant.now();
                    var db = jdbc.queryForMap("SELECT now() AS tx, clock_timestamp() AS wall");
                    MockOidcProvider.respond(request, 200, json.writeValueAsString(Map.of(
                            "app", app.toString(), "jvmBefore", before.toString(), "jvmAfter", Instant.now().toString(),
                            "dbTx", ((Timestamp) db.get("tx")).toInstant().toString(),
                            "dbWall", ((Timestamp) db.get("wall")).toInstant().toString())));
                    return;
                }
                case "today" -> when(clock.instant()).thenReturn(fixtureDate.atTime(9, 0).atZone(SEOUL).toInstant());
                case "tomorrow" -> when(clock.instant()).thenReturn(fixtureDate.plusDays(1).atTime(9, 0).atZone(SEOUL).toInstant());
                case "reset" -> when(clock.instant()).thenAnswer(invocation -> Instant.now());
                default -> {
                    MockOidcProvider.respond(request, 400, "{}");
                    return;
                }
            }
            MockOidcProvider.respond(request, 200, "{}");
        });
        var pushState = provider.server.createContext("/browser-fixture/push", request -> {
            if (!request.getRequestMethod().equals("GET")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            var query = request.getRequestURI().getRawQuery();
            UUID id = UUID.fromString(formValue(query, "id"));
            String result = switch (formValue(query, "kind")) {
                case "jobs" -> json.writeValueAsString(jdbc.query("""
                        SELECT schedule_revision, due_at, status FROM reminder_jobs WHERE meeting_id = ?
                        ORDER BY schedule_revision, id
                        """, (row, index) -> Map.of("revision", row.getInt("schedule_revision"),
                                "dueAt", row.getTimestamp("due_at").toInstant().toString(), "status",
                                row.getString("status")), id));
                case "subscription" -> json.writeValueAsString(jdbc.queryForObject("""
                        SELECT revoked_at IS NULL FROM push_subscriptions WHERE id = ?
                        """, Boolean.class, id));
                default -> "{}";
            };
            MockOidcProvider.respond(request, 200, result);
        });
        var autoNotices = "1".equals(System.getenv("SHAREROOM_TEAM_NOTICE_SMOKE")) ? provider.server.createContext("/browser-fixture/team-notices", request -> {
            if (!request.getRequestMethod().equals("POST")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            for (int i=0; i<16 && teamNotices.publishNext(); i++) {}
            MockOidcProvider.respond(request, 200, "{}");
        }) : null;
        boolean verifySupport = "1".equals(System.getenv("SHAREROOM_SUPPORT_BROWSER_SMOKE"));
        boolean verifyIncidents = "1".equals(System.getenv("SHAREROOM_INCIDENT_BROWSER_SMOKE"));
        boolean verifyEntitlements = "1".equals(System.getenv("SHAREROOM_ENTITLEMENTS_BROWSER_SMOKE"));
        var supportFixture = verifySupport || verifyEntitlements ? provider.server.createContext("/browser-fixture/support", request -> {
            if (!request.getRequestMethod().equals("POST")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            var fixture = json.readTree(request.getRequestBody());
            UUID team = UUID.fromString(fixture.path("teamId").asString());
            UUID operator = UUID.fromString(fixture.path("operatorId").asString());
            jdbc.update("INSERT INTO operator_roles (account_id, team_id) VALUES (?, ?)", operator, team);
            if (verifyIncidents) jdbc.update("INSERT INTO incident_operators (account_id) VALUES (?) ON CONFLICT DO NOTHING", operator);
            if (fixture.hasNonNull("incidentReaderId")) {
                jdbc.update("INSERT INTO incident_operators (account_id) VALUES (?) ON CONFLICT DO NOTHING",
                        UUID.fromString(fixture.path("incidentReaderId").asString()));
            }
            if (fixture.hasNonNull("aiReaderId")) {
                jdbc.update("INSERT INTO ai_usage_readers (account_id) VALUES (?) ON CONFLICT DO NOTHING",
                        UUID.fromString(fixture.path("aiReaderId").asString()));
            }
            if (verifyIncidents) jdbc.execute("""
                    ALTER TABLE meetings ADD CONSTRAINT smoke_meeting_error
                    CHECK (title <> 'smoke-failed-meeting') NOT VALID
                    """);
            if (fixture.hasNonNull("dispatchId")) jdbc.update("""
                    UPDATE notice_delivery_attempts a SET status = 'FAILED', attempt_count = 1,
                        attempted_at = CURRENT_TIMESTAMP, finished_at = CURRENT_TIMESTAMP, error_code = 'HTTP_503'
                    FROM notice_recipients r WHERE r.id = a.recipient_id AND r.dispatch_id = ? AND r.team_id = ?
                    """, UUID.fromString(fixture.path("dispatchId").asString()), team);
            MockOidcProvider.respond(request, 200, "{}");
        }) : null;
        var incidentFixture = verifyIncidents ? provider.server.createContext("/browser-fixture/incident", request -> {
            if (!request.getRequestMethod().equals("POST")) {
                MockOidcProvider.respond(request, 405, "{}");
                return;
            }
            var fixture = json.readTree(request.getRequestBody());
            UUID id = UUID.fromString(fixture.path("incidentId").asString());
            jdbc.update("""
                    UPDATE incidents SET github_state = 'LINKED', github_number = 77,
                        github_url = 'https://github.com/ops-fixture/incidents/issues/77'
                    WHERE id = ? AND github_state = 'READY'
                    """, id);
            MockOidcProvider.respond(request, 200, "{}");
        }) : null;
        var command = new ProcessBuilder("node", System.getenv("SHAREROOM_TEAM_BROWSER_SMOKE"));
        command.environment().put("SHAREROOM_BROWSER_BACKEND", app("/").toString());
        command.environment().put("SHAREROOM_BROWSER_OIDC", provider.origin());
        Process browser = null;
        try {
            browser = command.inheritIO().start();
            int timeout = "1".equals(System.getenv("SHAREROOM_MEETING_BROWSER_SMOKE")) ? 300 : 150;
            if ("1".equals(System.getenv("SHAREROOM_TODAY_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_PUSH_BROWSER_SMOKE"))) timeout += 180;
            if ("1".equals(System.getenv("SHAREROOM_PREPARATION_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_REPEAT_PILOT_SMOKE"))) timeout += 180;
            if ("1".equals(System.getenv("SHAREROOM_SETTINGS_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_PLANNER_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_ROUTINE_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_SHARE_TASK_BROWSER_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_MEETING_COORDINATION_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_VERSIONED_MATERIALS_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_MEETING_DRAFTS_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_LIVE_MEETING_SMOKE"))) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_CONNECTED_PLANNER_SMOKE"))) timeout += 120;
            if ("1".equals(System.getenv("SHAREROOM_MEDIA_SMOKE"))) timeout += 180;
            if ("1".equals(System.getenv("SHAREROOM_NOTICE_BROWSER_SMOKE"))) timeout += 150;
            if (autoNotices != null) timeout += 120;
            if (verifySupport) timeout += 150;
            if (verifyEntitlements) timeout += 150;
            if ("1".equals(System.getenv("SHAREROOM_DATA_BROWSER_SMOKE"))) timeout += 150;
            if (verifyIncidents) timeout += 60;
            assertThat(browser.waitFor(timeout, TimeUnit.SECONDS)).as("Chrome acceptance finished").isTrue();
            assertThat(browser.exitValue()).as("Chrome acceptance exit code").isZero();
        } finally {
            if (browser != null && browser.isAlive()) browser.destroyForcibly();
            provider.server.removeContext(expiry);
            provider.server.removeContext(browserClock);
            provider.server.removeContext(pushState);
            if (autoNotices != null) provider.server.removeContext(autoNotices);
            if (supportFixture != null) provider.server.removeContext(supportFixture);
            if (incidentFixture != null) provider.server.removeContext(incidentFixture);
        }
    }

    private String membershipId(Browser browser, String teamPath, int index) throws Exception {
        var response = browser.get(teamPath);
        assertThat(response.statusCode()).isEqualTo(200);
        return json.readTree(response.body()).get("members").get(index).get("membershipId").asString();
    }

    private String ownMembershipId(Browser browser, String teamPath) throws Exception {
        String account = json.readTree(browser.get("/api/me").body()).path("id").asString();
        return json.readTree(browser.get(teamPath).body()).path("members").valueStream()
                .filter(member -> member.path("accountId").asString().equals(account)).findFirst().orElseThrow()
                .path("membershipId").asString();
    }

    private String createTeamPath(Browser leader, String csrf) throws Exception {
        var response = leader.createTeam(UUID.randomUUID().toString(), csrf, "{\"name\":\"초대 검증 팀\"}");
        assertThat(response.statusCode()).isEqualTo(201);
        return "/api/teams/" + json.readTree(response.body()).get("id").asString();
    }

    private InvitationLink issue(Browser leader, String path, String csrf) throws Exception {
        var response = leader.write(path, "POST", csrf, null);
        assertThat(response.statusCode()).isEqualTo(201);
        assertPrivateNoStore(response);
        var body = json.readTree(response.body());
        URI url = URI.create(body.get("inviteUrl").asString());
        String fragment = url.getRawFragment();
        assertThat(fragment != null && fragment.startsWith("token=")).isTrue();
        return new InvitationLink(UUID.fromString(body.get("id").asString()), url,
                fragment.substring("token=".length()), Instant.parse(body.get("expiresAt").asString()));
    }

    private record InvitationLink(UUID id, URI url, String token, Instant expiresAt) {
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named="SHAREROOM_QUERY_PLANS", matches="1")
    void comparesSearchAndOperatorPlans() throws Exception {
        var benchmark = new QueryPlanComparison(jdbc);
        var small = signIn("plan-small", "일반 팀");
        var hot = signIn("plan-hot", "인기 팀");
        var smallPath = createTeamPath(small, csrfToken(small));
        var hotPath = createTeamPath(hot, csrfToken(hot));
        benchmark.seed(pathId(smallPath), accountId(small), 80);
        benchmark.seed(pathId(hotPath), accountId(hot), 1200);
        jdbc.execute("ANALYZE");
        benchmark.compare("small", pathId(smallPath), accountId(small), smallPath, 80,
                path -> assertThat(small.get(path).statusCode()).as(path).isEqualTo(200));
        benchmark.compare("hot", pathId(hotPath), accountId(hot), hotPath, 1200,
                path -> assertThat(hot.get(path).statusCode()).as(path).isEqualTo(200));
        benchmark.save();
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
        signIn(browser, subject, name);
        return browser;
    }

    private void signIn(Browser browser, String subject, String name) throws Exception {
        signIn(browser, subject, name, null);
    }

    private void signIn(Browser browser, String subject, String name, java.net.http.HttpHeaders landing) throws Exception {
        var start = browser.get("/oauth2/authorization/google");
        assertThat(start.statusCode()).isEqualTo(302);
        var firstCookie = (landing == null ? start.headers() : landing).allValues("set-cookie")
                .stream().filter(c -> c.startsWith("SESSION=")).findFirst().orElseThrow();
        assertThat(firstCookie).contains("SESSION=", "HttpOnly", "SameSite=Lax")
                .doesNotContain("Max-Age=2592000");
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
        assertThat(callback.headers().allValues("set-cookie")).anySatisfy(cookie ->
                assertThat(cookie).contains("SESSION=", "HttpOnly", "SameSite=Lax", "Max-Age=2592000"));
        assertThat(browser.sessionCookie()).isNotEqualTo(anonymousSession);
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

    private static void assertPrivateNoStore(HttpResponse<?> response) {
        assertThat(response.headers().firstValue("cache-control")).contains("private, no-store");
    }

    static String formValue(String encoded, String key) {
        for (String item : encoded.split("&")) {
            var pair = item.split("=", 2);
            if (URLDecoder.decode(pair[0], StandardCharsets.UTF_8).equals(key)) {
                return URLDecoder.decode(pair[1], StandardCharsets.UTF_8);
            }
        }
        throw new IllegalArgumentException("Missing form field: " + key);
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "SHAREROOM_BASELINE", matches = "1")
    void measureReliabilityBaseline() throws Exception {
        var profiles = new int[]{100, 10000};
        var browsers = new java.util.ArrayList<Browser>();
        for (int rows : profiles) {
            var browser = signIn("baseline-" + rows, "측정 계정");
            browsers.add(browser);
            jdbc.update("""
                    INSERT INTO personal_tasks(id,owner_id,title,memo,created_at)
                    SELECT md5('baseline-' || ?::text || '-' || n)::uuid, ?, 'task ' || n, repeat('x',80),
                           timestamptz '2026-01-01 00:00:00Z' + n * interval '1 second'
                    FROM generate_series(1,?) n
                    """, rows, accountId(browser), rows);
        }
        jdbc.execute("ANALYZE personal_tasks");
        var pool = jdbc.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class);
        System.out.printf("BASELINE pool=%d%n", pool.getMaximumPoolSize());
        assertThat(pool.getMaximumPoolSize()).isEqualTo(4);
        for (int index = 0; index < profiles.length; index++) {
            var browser = browsers.get(index);
            int rows = profiles[index];
            for (int i = 0; i < 3; i++) {
                assertThat(readToday(browser).get("unplannedTasks").size()).isEqualTo(rows);
            }
            for (int round = 1; round <= 3; round++) {
                var samples = new long[20];
                int errors = 0;
                long bytes = 0;
                for (int i = 0; i < samples.length; i++) {
                    long start = System.nanoTime();
                    var response = browser.get("/api/today");
                    samples[i] = System.nanoTime() - start;
                    if (response.statusCode() != 200) errors++;
                    bytes += response.body().getBytes(StandardCharsets.UTF_8).length;
                }
                java.util.Arrays.sort(samples);
                System.out.printf(java.util.Locale.ROOT,
                        "BASELINE http rows=%d round=%d n=20 p50_ms=%.3f p95_ms=%.3f errors=%d mean_bytes=%d%n",
                        rows, round, samples[9] / 1e6, samples[18] / 1e6, errors, bytes / samples.length);
                assertThat(errors).isZero();
            }
        }
        var leader = browsers.getFirst();
        var teamPath = createTeamPath(leader, csrfToken(leader));
        UUID team = UUID.fromString(teamPath.substring(teamPath.lastIndexOf('/') + 1));
        for (int round = 1; round <= 3; round++) {
            // The publisher uses the application clock. PostgreSQL may run in a VM with a different clock.
            var due = Timestamp.from(clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS));
            int earlier = jdbc.queryForObject("SELECT count(*) FROM notice_dispatches WHERE status='PENDING' AND deliver_at<=?",
                    Integer.class, due);
            jdbc.update("""
                    INSERT INTO notice_dispatches(id,team_id,kind,title,body,deliver_at,status)
                    SELECT gen_random_uuid(),?,'TEAM','baseline','baseline',?,'PENDING'
                    FROM generate_series(1,20)
                    """, team, due);
            for (int i = 0; i < earlier + 20; i++) assertThat(notices.publishNext()).isTrue();
            var delays = jdbc.queryForList("""
                    SELECT 1000 * extract(epoch FROM r.created_at-d.deliver_at)
                    FROM notice_dispatches d JOIN notice_recipients r ON r.dispatch_id=d.id
                    WHERE d.team_id=? AND d.deliver_at=?
                    """, Double.class, team, due);
            assertThat(delays).hasSize(20);
            delays.sort(Double::compareTo);
            System.out.printf(java.util.Locale.ROOT,
                    "BASELINE notice round=%d n=20 p50_ms=%.3f p95_ms=%.3f%n", round, delays.get(9), delays.get(18));
        }
    }

    private final class Browser {
        void allowAnalytics() {
            var cookie = new java.net.HttpCookie("sr_analytics_v1", "yes");
            cookie.setVersion(0);
            cookie.setPath("/");
            cookies.getCookieStore().add(app("/"), cookie);
        }

        private final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
        private final HttpClient client = HttpClient.newBuilder().cookieHandler(cookies).build();

        HttpResponse<String> get(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(app(path)).build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> teamsEntry() throws Exception {
            return client.send(HttpRequest.newBuilder(app("/api/me")).header("X-Include-Teams", "1").build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> todayEntry() throws Exception {
            return client.send(HttpRequest.newBuilder(app("/api/me")).header("X-Include-Today", "1").build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> conditional(String path, String tag) throws Exception {
            return client.send(HttpRequest.newBuilder(app(path)).header("If-None-Match", tag).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<InputStream> eventStream(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(app(path)).header("Accept", "text/event-stream")
                    .timeout(Duration.ofSeconds(10)).build(), HttpResponse.BodyHandlers.ofInputStream());
        }

        HttpResponse<String> upload(String path, String key, String csrf, String name, byte[] bytes, String meetingId,
                String kind) throws Exception {
            return multipart(path, key, csrf, name, bytes, meetingId == null
                    ? Map.of("scope", "PRIVATE", "kind", kind)
                    : Map.of("scope", "MEETING", "meetingId", meetingId, "kind", kind));
        }

        HttpResponse<String> multipart(String path, String key, String csrf, String name, byte[] bytes,
                Map<String, String> fields) throws Exception {
            String boundary = "test-" + UUID.randomUUID();
            var form = new StringBuilder();
            fields.forEach((field, value) -> form.append("--").append(boundary)
                    .append("\r\nContent-Disposition: form-data; name=\"").append(field)
                    .append("\"\r\n\r\n").append(value).append("\r\n"));
            String prefix = form + "--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\"" + name + "\"\r\n"
                    + "Content-Type: application/octet-stream\r\n\r\n";
            var body = HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),
                    HttpRequest.BodyPublishers.ofByteArray(bytes), HttpRequest.BodyPublishers.ofString("\r\n--" + boundary + "--\r\n"));
            var request = HttpRequest.newBuilder(app(path)).timeout(Duration.ofSeconds(20))
                    .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                    .header("X-CSRF-TOKEN", csrf).header("Idempotency-Key", key).POST(body).build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> createTeam(String key, String csrfToken, String body) throws Exception {
            return postWithKey("/api/teams", key, csrfToken, body);
        }

        CompletableFuture<HttpResponse<String>> createTeamAsync(String key, String csrfToken, String body) {
            return postWithKeyAsync("/api/teams", key, csrfToken, body);
        }

        HttpResponse<String> postWithKey(String path, String key, String csrfToken, String body) throws Exception {
            return client.send(keyedPost(path, key, csrfToken, body), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> putWithKey(String path, String key, String csrfToken, String body) throws Exception {
            return client.send(writeRequest(path, "PUT", csrfToken, body).header("Idempotency-Key", key).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<Void> postWithKeyDiscardingBody(String path, String key, String csrfToken, String body)
                throws Exception {
            return client.send(keyedPost(path, key, csrfToken, body), HttpResponse.BodyHandlers.discarding());
        }

        CompletableFuture<HttpResponse<String>> postWithKeyAsync(String path, String key, String csrfToken, String body) {
            return client.sendAsync(keyedPost(path, key, csrfToken, body), HttpResponse.BodyHandlers.ofString());
        }

        private HttpRequest keyedPost(String path, String key, String csrfToken, String body) {
            var request = writeRequest(path, "POST", csrfToken, body);
            if (key != null) {
                request.header("Idempotency-Key", key);
            }
            return request.build();
        }

        HttpResponse<String> write(String path, String method, String csrfToken, String body) throws Exception {
            return client.send(writeRequest(path, method, csrfToken, body).build(), HttpResponse.BodyHandlers.ofString());
        }

        CompletableFuture<HttpResponse<String>> writeAsync(String path, String method, String csrfToken, String body) {
            return client.sendAsync(writeRequest(path, method, csrfToken, body).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> acceptInvitation(String token, String csrfToken) throws Exception {
            return write("/api/invitations/accept", "POST", csrfToken, json.writeValueAsString(Map.of("token", token)));
        }

        CompletableFuture<HttpResponse<String>> acceptInvitationAsync(String token, String csrfToken) {
            return writeAsync("/api/invitations/accept", "POST", csrfToken,
                    json.writeValueAsString(Map.of("token", token)));
        }

        private HttpRequest.Builder writeRequest(String path, String method, String csrfToken, String body) {
            var request = HttpRequest.newBuilder(app(path)).timeout(Duration.ofSeconds(15));
            if (body != null) {
                request.header("Content-Type", "application/json");
            }
            request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
            if (csrfToken != null) {
                request.header("X-CSRF-TOKEN", csrfToken);
            }
            return request;
        }

        HttpResponse<String> postLogout(String csrfToken) throws Exception {
            return postLogout(csrfToken, null);
        }

        HttpResponse<String> postLogout(String csrfToken, UUID subscriptionId) throws Exception {
            var request = HttpRequest.newBuilder(app("/api/logout"))
                    .POST(HttpRequest.BodyPublishers.noBody());
            if (csrfToken != null) {
                request.header("X-CSRF-TOKEN", csrfToken);
            }
            if (subscriptionId != null) {
                request.header("X-Push-Subscription-Id", subscriptionId.toString());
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
        @Bean @org.springframework.context.annotation.Primary
        com.oneul.shareroom.billing.infrastructure.StripeBilling localBilling(MockOidcProvider server, Clock clock) {
            return new com.oneul.shareroom.billing.infrastructure.StripeBilling("sk_test_fixture","whsec_fixture","price_fixture",
                    "http://localhost:5174","test",14900,clock,URI.create(server.origin()));
        }

        @Bean(destroyMethod = "close")
        MockOidcProvider provider() throws IOException, JOSEException {
            return new MockOidcProvider();
        }

        @Bean @org.springframework.context.annotation.Primary
        com.oneul.shareroom.ai.infrastructure.OpenAiClient localAiProvider(ObjectMapper json,MockOidcProvider server) {
            return new com.oneul.shareroom.ai.infrastructure.OpenAiClient(json,server.origin(),"oneul-synthetic-131-no-credential","text-fixture","audio-fixture");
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
        private final java.util.concurrent.CountDownLatch aiStarted=new java.util.concurrent.CountDownLatch(1),aiRelease=new java.util.concurrent.CountDownLatch(1),aiReturned=new java.util.concurrent.CountDownLatch(1);
        private final java.util.concurrent.atomic.AtomicInteger quotaMemoCalls = new java.util.concurrent.atomic.AtomicInteger();
        private final java.util.concurrent.atomic.AtomicBoolean failFirstAi=new java.util.concurrent.atomic.AtomicBoolean(true);
        private final HttpServer server;
        private final RSAKey key = new RSAKeyGenerator(2048).keyID("test-key").generate();
        private final Map<String, String> tokens = new ConcurrentHashMap<>();

        MockOidcProvider() throws IOException, JOSEException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/v1/checkout/sessions", request -> {
                String form = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String order = formValue(form,"subscription_data[metadata][order]");
                String team = formValue(form,"metadata[team]");
                boolean valid = "Bearer sk_test_fixture".equals(request.getRequestHeaders().getFirst("Authorization"))
                        && "2024-06-20".equals(request.getRequestHeaders().getFirst("Stripe-Version"))
                        && order.equals(request.getRequestHeaders().getFirst("Idempotency-Key"))
                        && order.equals(formValue(form,"metadata[order]"))
                        && team.equals(formValue(form,"subscription_data[metadata][team]"))
                        && "TEAM_MONTHLY".equals(formValue(form,"subscription_data[metadata][plan]"))
                        && "subscription".equals(formValue(form,"mode"))
                        && "1".equals(formValue(form,"line_items[0][quantity]"))
                        && "price_fixture".equals(formValue(form,"line_items[0][price]"))
                        && formValue(form,"success_url").endsWith("/teams/"+team);
                respond(request,valid ? 200 : 400,new ObjectMapper().writeValueAsString(Map.of(
                        "id","cs_test_"+order,"livemode",false,"currency","krw","amount_total",14900,"expires_at",Instant.now().plusSeconds(3600).getEpochSecond(),
                        "url","https://checkout.stripe.com/c/pay/"+order)));
            });
            server.createContext("/v1/subscriptions/", request -> {
                String id = request.getRequestURI().getPath().substring("/v1/subscriptions/".length());
                respond(request,200,new ObjectMapper().writeValueAsString(Map.of("id",id,"customer","cus_"+id.substring(4),
                        "livemode",false,"cancel_at_period_end",false)));
            });
            server.createContext("/v1/billing_portal/sessions", request -> {
                String form = new String(request.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String customer = formValue(form,"customer");
                respond(request,customer.startsWith("cus_") ? 200 : 400,new ObjectMapper().writeValueAsString(Map.of(
                        "livemode",false,"customer",customer,"url","https://billing.stripe.com/p/session/"+customer)));
            });
            server.createContext("/audio/transcriptions", request -> {
                var bytes=request.getRequestBody().readAllBytes();
                respond(request,new String(bytes,StandardCharsets.ISO_8859_1).contains("recording.webm")?200:400,"{\"text\":\"음성 원문 검증\",\"usage\":{\"type\":\"duration\",\"seconds\":1.5}}");
            });
            var deniedOnce = new java.util.concurrent.atomic.AtomicBoolean();
            server.createContext("/chat/completions", request -> {
                var mapper=new ObjectMapper();
                var payload=mapper.readTree(request.getRequestBody().readAllBytes());
                var parts=payload.path("messages").path(1).path("content");
                var input=mapper.readTree(parts.path(parts.size()-1).path("text").asString());
                String memo=input.path("text").asString("");
                if (memo.equals("필기 중 선택한 부분의 일정을 정리") && deniedOnce.compareAndSet(false, true)) {
                    respond(request, 401, "revoked-test-sentinel");
                    return;
                }
                if (memo.equals("한도 복구 검증 메모")) quotaMemoCalls.incrementAndGet();
                if(memo.contains("최초 실패") && failFirstAi.getAndSet(false)) {respond(request,503,"{}");return;}
                if(memo.contains("응답 대기")) {
                    aiStarted.countDown();try {aiRelease.await(10,TimeUnit.SECONDS);}catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
                }
                var result=mapper.createObjectNode();
                var items=result.putArray("items");
                for(String resource:memo.contains("전체유형")?List.of("TASK","EVENT","ROUTINE","REFLECTION"):List.of("TASK","TASK")) {
                    items.addObject().put("resource",resource).put("title",items.size()==1?"보고서 검토":"후속 작업").put("note","승인한 원문에서 작성").put("decision","다음 실험을 진행").put("action",memo.contains("선택 항목 삭제")?"REMOVE":"CREATE")
                        .put("plannedDate",LocalDate.now(SEOUL).toString()).put("startsAt",Instant.now().plusSeconds(3600).toString()).putArray("needsConfirmation").add("DATE");
                }
                var clusters=result.putArray("clusters");
                if (input.hasNonNull("fieldAssist")) {
                    items.removeAll();
                    result.put("fieldSuggestion",input.path("fieldAssist").asString().equals("datetime-local")
                            ? "2030-12-21T13:00" : "검토한 문장");
                } else if (input.path("kind").asString().equals("PERSONAL_PLAN")) {
                    var format = payload.path("response_format");
                    var contract = format.path("json_schema");
                    var resourceTypes = contract.path("schema").path("properties").path("items")
                            .path("items").path("properties").path("resource").path("enum");
                    if (!format.path("type").asString("").equals("json_schema")
                            || !contract.path("strict").asBoolean(false)
                            || !resourceTypes.equals(mapper.valueToTree(List.of("TASK", "EVENT", "ROUTINE", "REFLECTION")))) {
                        // The previous JSON-only request permitted the model to echo the input kind.
                        ((ObjectNode) items.get(0)).put("resource", "PERSONAL_PLAN");
                    }
                }
                if(input.path("kind").asString().equals("SEMANTIC_FEEDBACK")) {
                    var ids=clusters.addObject().put("label","관련 의견").putArray("feedbackIds");
                    for(var s:input.path("sources")) if(s.has("body")) ids.add(s.path("id").asString());
                }
                respond(request,200,mapper.writeValueAsString(Map.of("usage",Map.of("prompt_tokens",12,"completion_tokens",0),"choices",List.of(Map.of("message",Map.of("content",result.toString()))))));
                if(memo.contains("응답 대기")) aiReturned.countDown();
            });
            server.createContext("/authorize", this::authorizeBrowserAccount);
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

        private void authorizeBrowserAccount(HttpExchange request) throws IOException {
            var query = request.getRequestURI().getRawQuery();
            String account = formValue(query, "fixture_account");
            String name = switch (account) {
                case "a" -> "박여름";
                case "b" -> "김가을";
                case "c" -> "정겨울";
                case "push-a" -> "알림 팀장";
                case "push-b" -> "알림 멤버";
                case "push-c" -> "전환 계정";
                case "repeat-a", "repeat-b", "repeat-c", "repeat-d", "repeat-e", "repeat-f" ->
                        "반복 모임 검증 " + account.substring("repeat-".length()).toUpperCase(Locale.ROOT);
                default -> throw new IllegalArgumentException("Unknown browser fixture account");
            };
            URI callback = URI.create(formValue(query, "redirect_uri"));
            if (!"http".equals(callback.getScheme()) || !"127.0.0.1".equals(callback.getHost())
                    || !"/login/oauth2/code/google".equals(callback.getPath()) || callback.getRawQuery() != null) {
                respond(request, 400, "{}");
                return;
            }
            try (request) {
                String code = issueCode("browser-team-" + account, name, formValue(query, "nonce"));
                String state = URLEncoder.encode(formValue(query, "state"), StandardCharsets.UTF_8);
                request.getResponseHeaders().set("Location", callback + "?code=" + code + "&state=" + state);
                request.sendResponseHeaders(302, -1);
            } catch (JOSEException error) {
                throw new IOException("Mock OIDC signing failed", error);
            }
        }

        String origin() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        String issueCode(String subject, String name, String nonce) throws JOSEException {
            var now = Instant.now();
            var claims = new JWTClaimsSet.Builder().issuer(origin()).subject(subject).audience(CLIENT_ID)
                    .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                    .claim("nonce", nonce).claim("name", name)
                    .claim("email", subject + "@example.org").claim("email_verified", true).build();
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
