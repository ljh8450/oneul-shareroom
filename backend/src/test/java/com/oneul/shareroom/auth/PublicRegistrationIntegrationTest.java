package com.oneul.shareroom.auth;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles("pilot")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "google.client.id=false", "spring.flyway.enabled=true", "SHAREROOM_PUBLIC_ORIGIN=https://public.example.org",
        "SHAREROOM_REGISTRATION_MODE=PUBLIC", "SHAREROOM_AI_DAILY_CALL_LIMIT=4"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class PublicRegistrationIntegrationTest extends PilotSignInSupport {
    @Autowired AiCallUsage usage;

    @Test
    void newAccountStartsAloneAndDelegatedReaderCannotManageOtherAccounts() throws Exception {
        var callback = signIn("new-participant");
        assertThat(location(callback)).isEqualTo("/");
        var cookie = sessionCookie(callback).split(";", 2)[0];
        assertThat(get("/api/today", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/api/teams", cookie).statusCode()).isEqualTo(200);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM memberships", Integer.class)).isZero();
        assertThat(get("/api/operator/ai-usage", cookie).statusCode()).isEqualTo(403);
        var id = jdbc.queryForObject("SELECT id FROM accounts WHERE oidc_subject='new-participant'", UUID.class);
        jdbc.update("INSERT INTO ai_usage_readers VALUES (?)", id);
        assertThat(get("/api/operator/ai-usage", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/api/operator/roles/" + id, cookie).statusCode()).isEqualTo(403);
        assertThat(get("/api/operator/tickets", cookie).statusCode()).isEqualTo(403);
        jdbc.update("DELETE FROM ai_usage_readers WHERE account_id=?", id);
        assertThat(get("/api/operator/ai-usage", cookie).statusCode()).isEqualTo(403);
    }

    @Test
    void concurrentCallsAcrossFeaturesRespectTheSharedCap() throws Exception {
        var id = usage.begin("MEETING_TRANSCRIPT", "TRANSCRIPTION", "audio");
        usage.finish(id, false, new AiCallUsage.Usage(null, null, null));
        usage.finish(id, true, new AiCallUsage.Usage(null, null, 0.0));
        var failed = usage.report(null).breakdown().getFirst();
        assertThat(failed.failures()).isOne();
        assertThat(failed.missingUsage()).isOne();
        assertThat(failed.audioSeconds()).isNull();
        try (var pool = Executors.newFixedThreadPool(6)) {
            var results = pool.invokeAll(IntStream.range(0, 10).mapToObj(i -> (Callable<Boolean>) () -> {
                try { usage.reserve("PERSONAL_PLAN", "GENERATION"); return true; }
                catch (AiCallUsage.LimitReached full) { return false; }
            }).toList());
            int allowed = 0;
            for (var r : results) if (r.get()) allowed++;
            assertThat(allowed).isEqualTo(3);
        }
        assertThat(usage.report(null).total()).isEqualTo(4);
        assertThat(usage.report(null).features()).hasSize(2);
        assertThat(usage.report(usage.today().minusDays(1)).total()).isZero();
    }
}
