package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ShareroomApplication;
import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.ai.infrastructure.AiTransportFixture;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.ai.infrastructure.AiTransportFixture.Reply.DRAFT;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@Testcontainers
@DirtiesContext
@SpringBootTest(properties = {"SHAREROOM_AI_PAUSED=true", "shareroom.ai.worker.enabled=true",
        "shareroom.budgets.ai=enforce", "shareroom.budgets.pending-jobs=1",
        "spring.datasource.hikari.maximum-pool-size=4", "spring.session.jdbc.cleanup-cron=-",
        "google.client.id=false", "shareroom.push.worker.enabled=false", "shareroom.notices.scheduler.enabled=false"})
class AiPauseIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired AiJobs paused;
    @Autowired AiWorker worker;
    @Autowired WebApplicationContext context;
    @Autowired JdbcTemplate db;
    @Autowired ObjectMapper json;
    @MockitoBean AiPipeline provider;

    @AfterEach
    void clearPrincipal() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void pausedInstanceKeepsReadsAndReplaysWhileOnlyTheResumedInstanceCanSend() throws Exception {
        var owner = UUID.randomUUID();
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'합성')",
                owner, owner.toString());
        // Both configurations use the same migrated database. The active scheduler
        // is driven manually so that no background transfer can race an assertion.
        try (var resumed = new SpringApplicationBuilder(ShareroomApplication.class).run(
                "--server.address=127.0.0.1", "--server.port=0", "--google.client.id=false",
                "--spring.datasource.url="+POSTGRES.getJdbcUrl(),
                "--spring.datasource.username="+POSTGRES.getUsername(),
                "--spring.datasource.password="+POSTGRES.getPassword(),
                "--spring.datasource.hikari.maximum-pool-size=4", "--spring.session.jdbc.cleanup-cron=-",
                "--shareroom.push.worker.enabled=false", "--shareroom.notices.scheduler.enabled=false",
                "--SHAREROOM_AI_PAUSED=false", "--shareroom.ai.worker.enabled=false")) {
            var active = resumed.getBean(AiJobs.class);
            assertThat(paused.paused()).isTrue();
            assertThat(active.paused()).isFalse();
            var sent = new ArrayList<String>();
            var run = new AiWorker(active, AiTransportFixture.pipeline(json, sent, DRAFT, DRAFT, DRAFT, DRAFT, DRAFT),
                    db, resumed.getBean(AiCallUsage.class));
            var body = json.createObjectNode().put("kind","PERSONAL_PLAN").put("externalConsent",true)
                    .put("text","검토 준비");
            var command = new AiJobRequest(AiJobRequest.Kind.PERSONAL_PLAN, null, null, body);
            var startKey = UUID.randomUUID();
            var retryKey = UUID.randomUUID();
            var id = active.start(owner, startKey, command).id();
            assertThat(paused.hasClaimable()).isFalse();
            assertThat(active.hasClaimable()).isTrue();
            run.process();
            assertThat(active.hasClaimable()).isFalse();
            active.retry(owner, id, json.createObjectNode(), retryKey);
            assertThat(active.hasClaimable()).isTrue();
            run.process();
            assertThat(active.get(owner, id).status()).isEqualTo("REVIEW");
            assertThat(sent).hasSize(2);
            sent.clear();

            var stranded = active.start(owner, UUID.randomUUID(), command).id();
            var lease = active.claim();
            assertThat(lease.job().id()).isEqualTo(stranded);
            assertThat(active.hasClaimable()).isFalse();
            db.update("UPDATE ai_jobs SET leased_at=NULL WHERE id=?", stranded);
            assertThat(active.hasClaimable()).isTrue();
            var legacy = active.start(owner, UUID.randomUUID(), command).id();
            db.update("UPDATE ai_jobs SET status='RUNNING',leased_at=now()-interval '4 minutes' WHERE id=?", legacy);
            var pending = active.start(owner, UUID.randomUUID(), command).id();
            var discarded = active.start(owner, UUID.randomUUID(), command).id();
            var expired = active.start(owner, UUID.randomUUID(), command).id();
            db.update("UPDATE ai_jobs SET created_at=now()-interval '31 days' WHERE id=?", expired);

            // The MVC controller and exception handler run with a synthetic authenticated principal.
            var user = mock(AccountOidcUser.class);
            when(user.getAccountId()).thenReturn(owner);
            SecurityContextHolder.getContext().setAuthentication(
                    UsernamePasswordAuthenticationToken.authenticated(user, null, List.of()));
            var mvc = MockMvcBuilders.webAppContextSetup(context).build();
            String jobs = "/api/ai/jobs", retry = jobs + "/" + id + "/retry";
            mvc.perform(get(jobs + "/" + id)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("REVIEW"));
            mvc.perform(get(jobs + "/" + pending + "/status")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("PENDING"));
            mvc.perform(post(jobs).header("Idempotency-Key",startKey).contentType("application/json").content(body.toString()))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.id").value(id.toString()));
            mvc.perform(post(retry).header("Idempotency-Key",retryKey).contentType("application/json").content("{}"))
                    .andExpect(status().isAccepted()).andExpect(jsonPath("$.status").value("REVIEW"));
            mvc.perform(post(retry).header("Idempotency-Key",retryKey).contentType("application/json")
                            .content("{\"refreshTarget\":true}")).andExpect(status().isConflict());

            var newStart = UUID.randomUUID();
            var newRetry = UUID.randomUUID();
            int before = db.queryForObject("SELECT count(*) FROM ai_jobs", Integer.class);
            for (var path : List.of(jobs, retry)) {
                mvc.perform(post(path).header("Idempotency-Key", path.equals(jobs) ? newStart : newRetry)
                                .contentType("application/json").content(path.equals(jobs) ? body.toString() : "{}"))
                        .andExpect(status().isServiceUnavailable()).andExpect(header().string("Retry-After","60"))
                        .andExpect(header().string("Cache-Control","private, no-store"))
                        .andExpect(jsonPath("$.code").value("AI_PAUSED"));
            }
            assertThat(db.queryForObject("SELECT count(*) FROM write_requests WHERE request_key IN (?,?)",
                    Integer.class, newStart, newRetry)).isZero();
            assertThat(db.queryForObject("SELECT count(*) FROM ai_jobs", Integer.class)).isEqualTo(before);
            assertThat(paused.get(owner, id).status()).isEqualTo("REVIEW");
            mvc.perform(delete(jobs + "/" + discarded + "/input")).andExpect(status().isNoContent());
            assertThat(paused.status(owner, discarded)).isEqualTo(new AiJobs.Status("CANCELED",true));
            worker.purge();
            assertThat(db.queryForObject("SELECT count(*) FROM ai_jobs WHERE id=?", Integer.class, expired)).isZero();
            worker.poll();
            worker.process();
            assertThat(paused.claim()).isNull();
            assertThatThrownBy(() -> paused.beginTransfer(lease, "GENERATION", "mock")).isInstanceOf(ApiFailure.class);
            verifyNoInteractions(provider);
            assertThat(sent).isEmpty();
            assertThat(db.queryForObject("SELECT count(*) FROM ai_call_attempts", Integer.class)).isEqualTo(2);
            assertThat(paused.status(owner, stranded).status()).isEqualTo("RUNNING");
            assertThat(paused.status(owner, legacy).status()).isEqualTo("RUNNING");
            assertThat(paused.status(owner, pending).status()).isEqualTo("PENDING");

            for (int i=0; i<4; i++) run.process();
            for (var stale : List.of(stranded,legacy)) {
                var failed = active.get(owner, stale);
                assertThat(failed.status()).isEqualTo("FAILED");
                assertThat(failed.errorCode()).isEqualTo("PROVIDER_UNKNOWN");
            }
            assertThat(sent).containsExactly("/chat/completions");
            assertThat(active.get(owner, pending).status()).isEqualTo("REVIEW");
            var created = active.start(owner, newStart, command).id();
            active.retry(owner, id, json.createObjectNode(), newRetry);
            run.process();
            run.process();
            assertThat(active.start(owner, newStart, command).id()).isEqualTo(created);
            assertThat(active.retry(owner, id, json.createObjectNode(), newRetry).status()).isEqualTo("REVIEW");
            assertThat(active.claim()).isNull();
            assertThat(sent).hasSize(3);
            assertThat(db.queryForObject("SELECT count(*) FROM ai_call_attempts", Integer.class)).isEqualTo(5);
            verifyNoInteractions(provider);
        }
    }
}
