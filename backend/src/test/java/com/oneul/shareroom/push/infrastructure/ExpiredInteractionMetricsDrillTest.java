package com.oneul.shareroom.push.infrastructure;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.oneul.shareroom.api.ApiRequest;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@DirtiesContext
@EnabledIfEnvironmentVariable(named="SHAREROOM_METRICS_DRILL",matches="1")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
        "server.address=127.0.0.1","google.client.id=false","spring.profiles.active=metrics",
        "spring.datasource.hikari.connection-init-sql=SET lock_timeout='6s'",
        "shareroom.push.worker.enabled=false","shareroom.notices.scheduler.enabled=false",
        "shareroom.ai.worker.enabled=false","spring.datasource.hikari.maximum-pool-size=4"})
class ExpiredInteractionMetricsDrillTest {
    @Container @ServiceConnection static final PostgreSQLContainer PG = new PostgreSQLContainer("postgres:17.12");
    static final String TOKEN = UUID.randomUUID().toString();
    @DynamicPropertySource static void token(DynamicPropertyRegistry properties) {
        properties.add("shareroom.metrics.token",() -> TOKEN);
    }

    @Autowired JdbcTemplate db;
    @Autowired MeterRegistry registry;
    @Autowired PushQueueMetrics metrics;
    @LocalServerPort int port;

    @Test
    void expiredRowsHaveAnIndependentGaugeThatGoesMissingOnALockTimeout() throws Exception {
        assertThat(PG.getHost()).isIn("localhost","127.0.0.1");
        UUID receiver = UUID.randomUUID();
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture','recipient','합성')",
                receiver);
        String endpoint = "https://example.invalid/"+receiver;
        db.update("""
                INSERT INTO push_subscriptions(id, account_id, endpoint, endpoint_digest, p256dh, auth, registered_session_id)
                VALUES(gen_random_uuid(),?,?,?,'synthetic','synthetic',gen_random_uuid())
                """,receiver,endpoint,ApiRequest.sha256(endpoint));
        db.update("""
                WITH senders AS (
                    INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)
                    SELECT gen_random_uuid(),'fixture',n::text,'합성' FROM generate_series(1,10000) AS n RETURNING id)
                INSERT INTO friendships(id,sender,recipient,created_at)
                SELECT gen_random_uuid(),id,?,now()-interval '2 days' FROM senders
                """,receiver);
        db.update("UPDATE interaction_inbox SET happened_at=now()-interval '2 days'");
        assertThat(db.update("""
                UPDATE interaction_push SET pending=false
                WHERE notice_id IN (SELECT notice_id FROM interaction_push ORDER BY notice_id LIMIT 9900)
                """)).isEqualTo(9900);
        db.execute("ANALYZE interaction_inbox");
        db.execute("ANALYZE interaction_push");
        metrics.refresh();
        metrics.refreshExpired();
        var samples = new ArrayList<Long>();
        for (int n=0;n<20;n++) {
            long begin = System.nanoTime();
            metrics.refreshExpired();
            samples.add(System.nanoTime()-begin);
        }
        samples.sort(Long::compare);
        registry.counter("shareroom.write.admissions","feature","chat","result","allowed").increment();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/actuator/prometheus"))
                    .timeout(Duration.ofSeconds(10));
            var denied = client.send(request.build(),HttpResponse.BodyHandlers.discarding());
            assertThat(denied.statusCode()).isIn(401,403);
            var authorized = request.header("Authorization","Bearer "+TOKEN).build();
            String data = scrape(client,authorized);
            assertThat(data).contains("shareroom_push_interaction_expired_pending 100.0",
                    "shareroom_push_interaction_unconfirmed 0.0","shareroom_push_interaction_no_device 0.0",
                    "shareroom_write_admissions_total","shareroom_ai_backlog 0.0")
                    .doesNotContain(TOKEN,receiver.toString(),endpoint);
            long wait;
            try (var blocker = db.getDataSource().getConnection()) {
                blocker.setAutoCommit(false);
                try (var statement = blocker.createStatement()) {
                    statement.execute("LOCK TABLE interaction_push IN ACCESS EXCLUSIVE MODE");
                    long begin = System.nanoTime();
                    metrics.refreshExpired();
                    wait = System.nanoTime()-begin;
                    assertThat(scrape(client,authorized)).contains("shareroom_push_interaction_expired_pending NaN");
                } finally { blocker.rollback(); }
            }
            assertThat(wait).isLessThan(TimeUnit.SECONDS.toNanos(5));
            metrics.refreshExpired();
            assertThat(scrape(client,authorized)).contains("shareroom_push_interaction_expired_pending 100.0");
            System.out.printf(Locale.ROOT,"EXPIRED total=10000 expired=100 samples=20 p95_ms=%.3f "
                    + "timeout_ms=%.3f observed=100,NaN,100%n",samples.get(18)/1e6,wait/1e6);
        }
    }

    private String scrape(HttpClient client,HttpRequest request) throws Exception {
        var response = client.send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return response.body();
    }
}
