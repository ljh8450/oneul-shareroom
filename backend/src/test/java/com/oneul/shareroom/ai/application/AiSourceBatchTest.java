package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiJobRequest;
import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import com.oneul.shareroom.api.ApiFailure;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.transaction.annotation.Transactional;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static org.assertj.core.api.Assertions.*;

@Testcontainers
@DirtiesContext
@Transactional
@SpringBootTest(properties = {"shareroom.ai.worker.enabled=false", "spring.session.jdbc.cleanup-cron=-",
        "SHAREROOM_AI_DAILY_CALL_LIMIT=30"})
class AiSourceBatchTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements");

    @Autowired JdbcTemplate db;
    @Autowired AiSources sources;
    @Autowired AiJobs jobs;
    @Autowired AiCallUsage usage;
    @Autowired ObjectMapper json;

    final UUID actor = UUID.randomUUID(), team = UUID.randomUUID(), meeting = UUID.randomUUID(),
            member = UUID.randomUUID();

    @BeforeEach
    void setup() {
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        db.update("INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name) VALUES(?,'fixture',?,'test')",
                actor, actor.toString());
        db.update("INSERT INTO teams(id,name) VALUES(?,'team')", team);
        db.update("INSERT INTO memberships(id,team_id,account_id,role,joined_at) VALUES(?,?,?,'LEADER',now())",
                member, team, actor);
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'test','UNSCHEDULED')", meeting, team);
    }

    private List<UUID> materials(int count) {
        return db.queryForList("""
                INSERT INTO materials(id,team_id,source_meeting_id,kind,title,url,created_by)
                SELECT gen_random_uuid(),?,?,'REFERENCE','material '||n,'https://example.invalid/'||n,?
                FROM generate_series(1,?) n RETURNING id
                """, UUID.class, team, meeting, actor, count).reversed();
    }

    private List<UUID> feedback(int count) {
        return db.queryForList("""
                INSERT INTO meeting_feedback(id,team_id,meeting_id,author_membership_id,kind,body,anchor,created_at)
                SELECT gen_random_uuid(),?,?,?,'FEEDBACK','feedback '||n,'{}'::jsonb,now()
                FROM generate_series(1,?) n RETURNING id
                """, UUID.class, team, meeting, member, count).reversed();
    }

    private ObjectNode input(List<UUID> materials, List<UUID> feedback) {
        var body = json.createObjectNode().put("externalConsent", true);
        body.set("sourceMaterialIds", json.valueToTree(materials));
        body.set("feedbackIds", json.valueToTree(feedback));
        return body;
    }

    private AiJobs.View submit(ObjectNode body) {
        return jobs.start(actor, UUID.randomUUID(),
                new AiJobRequest(AiJobRequest.Kind.SEMANTIC_FEEDBACK, team, meeting, body));
    }

    // Execute the two former per-ID SELECTs on the same rows and compare the entire ordered snapshot.
    private List<Map<String, Object>> previous(List<UUID> materials, List<UUID> feedback) {
        var rows = new ArrayList<Map<String, Object>>();
        for (var id : materials)
            rows.add(db.queryForMap("SELECT id,title,url FROM visible_team_materials WHERE id=? AND team_id=?",
                    id, team));
        for (var id : feedback)
            rows.add(db.queryForMap("SELECT id,body,version FROM meeting_feedback WHERE id=? AND team_id=? AND meeting_id=?",
                    id, team, meeting));
        return rows;
    }

    private int calls() {
        return db.queryForObject("""
                SELECT coalesce(sum(calls),0)::int FROM pg_stat_statements
                WHERE query LIKE 'SELECT id,title,url FROM visible_team_materials WHERE %'
                   OR query LIKE 'SELECT id,body,version FROM meeting_feedback WHERE %'
                """, Integer.class);
    }

    @Test
    void fullJobPreservesEveryReferenceCheckAndItsOrder() {
        var materials = materials(30);
        var feedback = feedback(100);
        db.execute("SELECT pg_stat_statements_reset()");
        var expected = previous(materials, feedback);
        for (int i = 1; i < 6; i++) previous(materials, feedback);
        int before = calls();
        assertThat(before).isEqualTo(780);
        db.execute("SELECT pg_stat_statements_reset()");

        var job = submit(input(materials, feedback));
        assertThat(job.input().path("sources")).isEqualTo(json.valueToTree(expected));
        assertThat(calls()).isEqualTo(4); // Submission and response.
        var work = jobs.claim();
        assertThat(work.sources()).isEqualTo(expected);
        assertThat(calls()).isEqualTo(8); // Authorization and provider payload.
        var attempt = jobs.beginTransfer(work, "GENERATION", "fixture");
        assertThat(calls()).isEqualTo(10);
        usage.finish(attempt, true, new AiCallUsage.Usage(null, null, null));
        var response = json.createObjectNode();
        response.putArray("clusters").addObject().put("label","group")
                .putArray("feedbackIds").add(feedback.getFirst().toString());
        jobs.finish(work, response, null);
        assertThat(jobs.status(actor, job.id()).status()).isEqualTo("REVIEW");
        int after = calls();
        assertThat(after).isEqualTo(12);
        assertThat(usage.report(null).total()).isOne();
        System.out.printf("AI_SOURCE_SQL materials=30 feedback=100 passes=6 before=%d after=%d%n", before, after);
    }

    @Test
    void noSelectionSkipsBothQueriesAndSingletonsStayScoped() {
        var materials = materials(1);
        var feedback = feedback(1);
        db.execute("SELECT pg_stat_statements_reset()");
        assertThat(sources.submitted(actor, team, meeting, json.createObjectNode())).isEmpty();
        assertThat(calls()).isZero();
        var one = input(materials, List.of());
        assertThat(sources.submitted(actor, team, meeting, one)).hasSize(1);
        assertThat(calls()).isOne();
        var two = input(List.of(), feedback);
        assertThat(sources.submitted(actor, team, meeting, two)).hasSize(1);
        assertThat(calls()).isEqualTo(2);
        unavailable(() -> sources.submitted(actor, UUID.randomUUID(), meeting, one));
        unavailable(() -> sources.submitted(actor, team, UUID.randomUUID(), two));
        unavailable(() -> sources.submitted(actor, UUID.randomUUID(), meeting, two));
    }

    @Test
    void duplicateOrTooManyIdsFailValidationAndMissingReferencesFailClosed() {
        var materials = materials(2);
        var feedback = feedback(2);
        var duplicate = List.of(materials.getFirst(), materials.getFirst());
        var repeated = List.of(feedback.getFirst(), feedback.getFirst());
        for (var body : List.of(input(duplicate, feedback), input(materials, repeated),
                input(materials(31), feedback), input(materials, feedback(101)))) {
            assertThatThrownBy(() -> sources.submitted(actor, team, meeting, body))
                    .isInstanceOf(ApiFailure.class).hasMessage(new ApiFailure(VALIDATION_FAILED).getMessage());
        }
        unavailable(() -> sources.submitted(actor, team, meeting,
                input(List.of(materials.getFirst(), UUID.randomUUID()), feedback)));
        unavailable(() -> sources.submitted(actor, team, meeting,
                input(materials, List.of(UUID.randomUUID(), feedback.getFirst()))));
    }

    @Test
    void revokedMaterialPreventsClaimAndAccessToTheRemainingRows() {
        var materials = materials(2);
        var job = submit(input(materials, feedback(2)));
        db.update("UPDATE materials SET revoked_at=now() WHERE id=?", materials.getLast());
        assertThat(jobs.claim()).isNull();
        assertThat(jobs.status(actor, job.id()).status()).isEqualTo("FAILED");
        unavailable(() -> jobs.get(actor, job.id()));
        assertThat(usage.report(null).total()).isZero();
    }

    @Test
    void historicalMaterialMustStillBeVisibleAtCompletion() {
        var materials = materials(2);
        var prior = UUID.randomUUID();
        db.update("INSERT INTO meetings(id,team_id,title,status) VALUES(?,?,'past','CANCELED')", prior, team);
        db.update("UPDATE materials SET source_meeting_id=? WHERE id=?", prior, materials.getFirst());
        var feedback = feedback(2);
        var job = submit(input(materials, feedback));
        var work = jobs.claim();
        var attempt = jobs.beginTransfer(work, "GENERATION", "fixture");
        usage.finish(attempt, true, new AiCallUsage.Usage(null, null, null));
        db.update("""
                INSERT INTO team_entitlements(team_id,plan,history_depth,search_enabled,
                    version_history_enabled,audit_history_enabled,metrics_enabled)
                VALUES(?,'FREE',0,false,false,false,false)
                """, team);
        var response = json.createObjectNode();
        response.putArray("clusters").addObject().put("label","group")
                .putArray("feedbackIds").add(feedback.getFirst().toString());
        jobs.finish(work, response, null);
        assertThat(jobs.status(actor, job.id()).status()).isEqualTo("FAILED");
        unavailable(() -> jobs.get(actor, job.id()));
        assertThat(usage.report(null).total()).isOne();
    }

    @Test
    void feedbackChangedAfterClaimBlocksTransferAndLeavingRemovesTheJob() {
        var feedback = feedback(2);
        var job = submit(input(materials(2), feedback));
        var work = jobs.claim();
        db.update("UPDATE meeting_feedback SET version=version+1 WHERE id=?", feedback.getFirst());
        unavailable(() -> jobs.beginTransfer(work, "GENERATION", "fixture"));
        assertThat(usage.report(null).total()).isZero();
        db.update("UPDATE memberships SET revoked_at=now() WHERE id=?", member);
        assertThatThrownBy(() -> jobs.get(actor, job.id())).isInstanceOf(ApiFailure.class);
        assertThatThrownBy(() -> jobs.beginTransfer(work, "GENERATION", "fixture")).isInstanceOf(ApiFailure.class);
        assertThat(usage.report(null).total()).isZero();
    }

    private static void unavailable(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call).isInstanceOf(ApiFailure.class)
                .hasMessage(new ApiFailure(DRAFT_SOURCE_UNAVAILABLE).getMessage());
    }
}
