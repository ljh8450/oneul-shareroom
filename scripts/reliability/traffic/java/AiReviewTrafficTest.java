package com.oneul.shareroom.auth;

import java.time.Instant;
import java.util.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Real loopback HTTP and JDBC. Seed completed reviews directly: no AI, media device or external call. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class AiReviewTrafficTest extends ServiceReliabilityTest {
    private static final int RAW_BYTES = 128 * 1024;
    private static final int APPLICATIONS = 20;
    private static final String JOBS = "/api/ai/jobs/";
    private FixtureApi.Session viewer;
    private String variant;
    private String audio;
    private int round;

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        variant = System.getenv("SR_AI_REVIEW");
        assertThat(variant).isIn("before", "after");
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        tx.execute(s -> seed(Instant.parse("2026-12-25T00:00:00Z"), 0, 7));
        // Random synthetic bytes avoid a trivially compressible placeholder. They are never decoded or played.
        byte[] bytes = new byte[RAW_BYTES];
        new Random(SEED).nextBytes(bytes);
        audio = "data:audio/webm;base64," + Base64.getEncoder().encodeToString(bytes);
        try (var api = new FixtureApi(port, json, provider)) {
            viewer = api.login(1);
            assertThat(viewer.owner).isEqualTo(key("user", 1));
            db.execute("ANALYZE");
            for (round = 0; round <= 3; round++) {
                review();
                history();
            }
        }
    }

    private void review() throws Exception {
        UUID task = key("review-task", round);
        UUID change = key("review-change", round);
        UUID job = key("review-job", round);
        db.update("INSERT INTO personal_tasks(id,owner_id,title) VALUES(?,?,'원래 할 일')", task, viewer.owner);
        var target = json.createObjectNode().put("resource", "TASK").put("id", task.toString())
                .put("title", "원래 할 일").put("version", 1).put("isCompleted", false);
        var input = json.createObjectNode().put("kind", "PERSONAL_AUDIO").put("externalConsent", true)
                .put("audio", audio).put("text", "제목 변경");
        input.set("target", target);
        input.putArray("sources");
        var result = json.createObjectNode().put("transcript", "바꾼 할 일");
        var proposal = result.putArray("proposals").addObject().put("resource", "TASK").put("action", "UPDATE")
                .put("id", change.toString()).put("resourceId", task.toString()).put("expectedVersion", 1);
        proposal.set("before", target);
        proposal.putObject("after").put("title", "바꾼 할 일");
        proposal.putArray("needsConfirmation");
        insert(job, "PERSONAL_AUDIO", input, result);
        String path = JOBS + job;
        var current = request("current", path + "/current", "GET", null, null, 200);
        assertThat(current.path("id").asString()).isEqualTo(task.toString());
        assertThat(current.path("title").asString()).isEqualTo("원래 할 일");
        var selection = json.createObjectNode();
        selection.putArray("items").addObject().put("changeId", change.toString()).put("expectedVersion", 1);
        var applied = request("apply", path + "/applications", "POST", key("review-apply", round), selection, 201);
        assertThat(applied.path("changedResourceIds").get(0).asString()).isEqualTo(task.toString());
        assertThat(applied.path("appliedChangeIds").get(0).asString()).isEqualTo(change.toString());
        assertThat(applied.path("undoneAt").isNull()).isTrue();
        assertTask(task, "바꾼 할 일", 2);
        var undone = request("undo", path + "/applications/" + applied.path("id").asString() + "/undo",
                "POST", key("review-undo", round), null, 200);
        assertThat(undone.path("id")).isEqualTo(applied.path("id"));
        assertThat(undone.path("undoneAt").isString()).isTrue();
        assertTask(task, "원래 할 일", 3);

        var detail = request("get", path, "GET", null, null, 200);
        assertThat(audio.equals(detail.path("input").path("audio").asString(""))).isTrue();
        assertThat(detail.path("applications")).hasSize(1);
        assertThat(detail.path("applications").get(0)).isEqualTo(undone);
        request("deleteInput", path + "/input", "DELETE", null, null, 204);
        var retained = viewer.get("retained", path);
        assertThat(retained.path("input").path("deleted").asBoolean()).isTrue();
        assertThat(retained.path("input").has("audio")).isFalse();
        assertThat(retained.path("result")).isEqualTo(detail.path("result"));

        // Exercise the alternate DELETE on an independent copy so it also starts with intact media.
        UUID separate = key("review-result", round);
        insert(separate, "PERSONAL_AUDIO", input, result);
        request("deleteResult", JOBS + separate + "/result", "DELETE", null, null, 204);
        var canceled = viewer.get("canceled", JOBS + separate);
        assertThat(canceled.path("result").isNull()).isTrue();
        assertThat(canceled.path("status").asString()).isEqualTo("CANCELED");
        assertThat(audio.equals(canceled.path("input").path("audio").asString(""))).isTrue();
    }

    private void assertTask(UUID task, String title, int version) {
        assertThat(db.queryForObject("""
                SELECT title=? AND version=? AND deleted_at IS NULL FROM personal_tasks WHERE id=? AND owner_id=?
                """, Boolean.class, title, version, task, viewer.owner)).isTrue();
    }

    private void insert(UUID id, String kind, JsonNode input, JsonNode result) {
        db.update("""
                INSERT INTO ai_jobs(id,owner_id,kind,input,result,status)
                VALUES(?,?,?,?::jsonb,?::jsonb,'REVIEW')
                """, id, viewer.owner, kind, input.toString(), result.toString());
    }

    private void history() throws Exception {
        UUID job = key("review-history", round);
        String path = JOBS + job;
        var input = json.createObjectNode().put("text", "이력 비교").put("kind", "PERSONAL_PLAN");
        var result = json.createObjectNode();
        result.putArray("proposals");
        insert(job, "PERSONAL_PLAN", input, result);
        var empty = request("emptyHistory", path, "GET", null, null, 200);
        assertThat(empty.path("applications").isArray()).isTrue();
        assertThat(empty.path("applications")).isEmpty();
        // Pairs share timestamps. Do not assume a particular order within each tie.
        String prefix = "history-" + round + "-";
        var expected = new HashMap<String,Integer>();
        tx.executeWithoutResult(status -> {
            for (int n = 0; n < APPLICATIONS; n++) {
                UUID app = key(prefix + "app", n);
                expected.put(app.toString(), n);
                db.update("""
                        INSERT INTO ai_applications(id,job_id,applied_at,undone_at)
                        VALUES(?,?,now()-interval '1 hour'+? * interval '1 second',CASE WHEN ? THEN now() END)
                        """, app, job, n / 2, n % 2 == 0);
                for (int k = 0; k < 2; k++) {
                    int pos = n * 2 + k;
                    db.update("""
                            INSERT INTO ai_applied_changes(job_id,change_id,application_id,resource,resource_id,after_version,previous)
                            VALUES(?,?,?,'TASK',?,1,'null'::jsonb)
                            """, job, key(prefix + "change", pos), app, key(prefix + "resource", pos));
                }
            }
        });
        var list = request("manyHistory", path, "GET", null, null, 200).path("applications");
        assertThat(list).hasSize(APPLICATIONS);
        var stamps = new HashSet<Instant>();
        for (int i = 0; i < list.size(); i++) {
            var row = list.get(i);
            int n = Objects.requireNonNull(expected.remove(row.path("id").asString()));
            assertThat(n / 2).isEqualTo(i / 2);
            assertThat(row.path("jobId").asString()).isEqualTo(job.toString());
            assertThat(row.path("undoneAt").isString()).isEqualTo(n % 2 == 0);
            stamps.add(Instant.parse(row.path("appliedAt").asString()));
            var resources = ids(prefix + "resource", n).stream().sorted().toList();
            assertThat(values(row.path("changedResourceIds"))).isEqualTo(resources);
            assertThat(values(row.path("appliedChangeIds"))).containsExactlyInAnyOrderElementsOf(ids(prefix + "change", n));
        }
        assertThat(stamps).hasSize(APPLICATIONS / 2);
        assertThat(expected).isEmpty();
    }

    private static List<String> ids(String prefix, int n) {
        return List.of(key(prefix, 2*n).toString(), key(prefix, 2*n+1).toString());
    }

    private static List<String> values(JsonNode array) {
        assertThat(array.isArray()).isTrue();
        return array.valueStream().map(value -> value.asString()).toList();
    }

    private JsonNode request(String name, String path, String method, UUID key, JsonNode body, int status) throws Exception {
        db.execute("SELECT pg_stat_statements_reset()");
        long sent = CountingSockets.sent.sum(), received = CountingSockets.received.sum();
        long start = System.nanoTime();
        byte[] response = viewer.send(name, method, path, key, body == null ? null : body.toString(),
                "application/json", status);
        long elapsed = System.nanoTime() - start;
        var data = new LinkedHashMap<String,Object>();
        data.put("variant", variant); data.put("round", round); data.put("phase", name);
        data.put("toDb", CountingSockets.sent.sum() - sent);
        data.put("fromDb", CountingSockets.received.sum() - received);
        data.put("status", status); data.put("body", response.length);
        data.put("durationUs", elapsed / 1000);
        data.put("rawBytes", name.endsWith("History") ? 0 : RAW_BYTES);
        data.put("audioFieldBytes", name.endsWith("History") ? 0 : audio.length());
        data.put("db", db.queryForMap("""
                SELECT sum(calls)::bigint AS calls,
                       coalesce(sum(calls) FILTER (WHERE query ILIKE '%ai_applications%'
                           OR query ILIKE '%ai_applied_changes%'),0)::bigint AS history_calls,
                       round(sum(total_exec_time)*1000)::bigint AS execus
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                    AND query NOT ILIKE '%pg_stat_statements%'
                """));
        System.out.println("AI_REVIEW " + json.writeValueAsString(data));
        return response.length == 0 ? json.nullNode() : json.readTree(response);
    }
}
