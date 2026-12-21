package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.push.application.PersonalReminders;
import com.oneul.shareroom.push.infrastructure.PersonalPushJobs;
import com.oneul.shareroom.push.infrastructure.WebPushSender;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@Testcontainers
@DirtiesContext
@Transactional
@SpringBootTest(properties = {"shareroom.ai.worker.enabled=false", "shareroom.push.worker.enabled=false",
        "shareroom.notices.scheduler.enabled=false", "spring.session.jdbc.cleanup-cron=-"})
class ClockBoundaryIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired JdbcTemplate db;
    @Autowired AiJobs jobs;
    @Autowired PersonalReminders reminders;
    @Autowired PersonalPushJobs deliveries;
    @Autowired ObjectMapper json;
    @MockitoBean Clock clock;

    private final UUID owner = UUID.randomUUID();
    private Instant reference;

    @BeforeEach
    void fixture() {
        // PostgreSQL now() is the transaction start for this entire test. clock_timestamp() keeps moving.
        reference = db.queryForObject("SELECT now()", Timestamp.class).toInstant();
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'clock',?,'합성')",
                owner, owner.toString());
    }

    @ParameterizedTest(name = "date skew={0} day={1}")
    @CsvSource({"-2,2028-02-28", "0,2028-02-29", "2,2028-02-29"})
    void aiContextUsesTheSameSeoulDayAsThePlanner(int offset, String expected) {
        when(clock.instant()).thenReturn(Instant.parse("2028-02-28T15:00:00Z").plusSeconds(offset));
        UUID id = jobs.start(owner, UUID.randomUUID(), new AiJobRequest(AiJobRequest.Kind.PERSONAL_AUDIO,
                null, null, json.createObjectNode().put("externalConsent", true)
                        .put("audio", "data:audio/webm;base64,AQID"))).id();
        assertThat(db.queryForObject("SELECT input->>'date' FROM ai_jobs WHERE id=?", String.class, id))
                .isEqualTo(expected);
        assertThat(count("ai_call_attempts")).isZero();
    }

    @ParameterizedTest(name = "lease skew={0} reverse={1}")
    @CsvSource({"-2,false", "0,false", "2,false", "2,true", "0,true", "-2,true"})
    void databaseTimeAloneControlsRecoveryOfAnOpenOrUnsentLease(int appSkew, boolean reverse) {
        when(clock.instant()).thenReturn(reference.plusSeconds(appSkew));
        for (int seconds : reverse ? new int[]{182,180,178} : new int[]{178,180,182}) {
            for (boolean sent : new boolean[]{false,true}) {
                UUID id = jobs.start(owner, UUID.randomUUID(), new AiJobRequest(AiJobRequest.Kind.PERSONAL_AUDIO,
                        null, null, json.createObjectNode().put("externalConsent", true)
                                .put("audio", "data:audio/webm;base64,AQID"))).id();
                var first = jobs.claim();
                assertThat(first.job().id()).isEqualTo(id);
                if (sent) jobs.beginTransfer(first, "TRANSCRIPTION", "fixture");
                db.update("UPDATE ai_jobs SET leased_at=? WHERE id=?", Timestamp.from(reference.minusSeconds(seconds)), id);
                var next = jobs.claim();
                assertThat(jobs.claim()).isNull();
                if (seconds <= 180) {
                    assertThat(next).isNull();
                    assertThat(jobs.finish(first, null, "PROVIDER_FAILED")).isNotNull();
                } else {
                    assertThat(jobs.finish(first, null, "PROVIDER_FAILED")).isNull();
                    if (sent) {
                        assertThat(next).isNull();
                        assertThat(jobs.get(owner, id).errorCode()).isEqualTo("PROVIDER_UNKNOWN");
                    } else {
                        assertThat(next.token()).isNotEqualTo(first.token());
                        assertThat(jobs.finish(next, null, "PROVIDER_FAILED")).isNotNull();
                    }
                }
            }
        }
        assertThat(count("ai_call_attempts")).isEqualTo(3);
        assertThat(count("ai_jobs WHERE status='FAILED'")).isEqualTo(6);
        assertThat(db.queryForObject("SELECT now()", Timestamp.class).toInstant()).isEqualTo(reference);
    }

    @ParameterizedTest(name = "reminder skew={0} reverse={1}")
    @CsvSource({"-2,false", "0,false", "2,false", "2,true", "0,true", "-2,true"})
    void applicationTimeControlsExpiryEvenForAnAlreadyClaimedReminder(int appSkew, boolean reverse) {
        var event = UUID.randomUUID();
        String endpoint = "https://push.example.test/clock";
        db.update("""
                INSERT INTO push_subscriptions(id,account_id,endpoint,endpoint_digest,p256dh,auth,registered_session_id)
                VALUES(gen_random_uuid(),?,?,?,'unused','unused',gen_random_uuid())
                """, owner, endpoint, ApiRequest.sha256(endpoint));
        db.update("INSERT INTO personal_events(id,owner_id,title,starts_at) VALUES(?,?,'합성',?)",
                event, owner, Timestamp.from(reference.plusSeconds(3600)));
        var due = reference.minusSeconds(3600);
        when(clock.instant()).thenReturn(due.minusSeconds(5));
        reminders.set(owner, PersonalReminders.Kind.PERSONAL_EVENT, event, true, due);
        for (int seconds : reverse ? new int[]{2,0,-2} : new int[]{-2,0,2}) {
            when(clock.instant()).thenReturn(due.plusSeconds(seconds));
            assertThat(deliveries.due()).hasSize(seconds >= 0 ? 1 : 0);
        }
        when(clock.instant()).thenReturn(reference.minusSeconds(3));
        var job = deliveries.due().getFirst();
        var claim = deliveries.claim(job);
        assertThat(claim).isNotNull();
        when(clock.instant()).thenReturn(reference.plusSeconds(appSkew));
        assertThat(deliveries.authorize(job, claim)).isEqualTo(appSkew < 0);
        if (appSkew < 0) {
            deliveries.finish(job, claim, new WebPushSender.Result(WebPushSender.Outcome.ACCEPTED, null, null));
        }
        assertThat(deliveries.authorize(job, claim)).isFalse();
        assertThat(deliveries.claim(job)).isNull();
        when(clock.instant()).thenReturn(reference.plusSeconds(120));
        assertThat(deliveries.due()).isEmpty();
        assertThat(count("personal_reminder_deliveries")).isOne();
        assertThat(count("personal_reminder_deliveries WHERE outcome='ACCEPTED'")).isEqualTo(appSkew < 0 ? 1 : 0);
    }

    private int count(String tableAndCondition) {
        return db.queryForObject("SELECT count(*) FROM " + tableAndCondition, Integer.class);
    }
}
