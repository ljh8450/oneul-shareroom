package com.oneul.shareroom.auth;

import java.io.ByteArrayInputStream;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Only the first session and paged day. Not the 600-request chat stress or a page-render test. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class TodayEntryTrafficTest extends ServiceReliabilityTest {
    private final List<FixtureApi.Session> users = new ArrayList<>();
    private final Map<UUID, JsonNode> expected = new ConcurrentHashMap<>();
    private final Queue<Long> http = new ConcurrentLinkedQueue<>();
    private final Queue<Long> journey = new ConcurrentLinkedQueue<>();
    private final LongAdder body = new LongAdder();
    private final int spreadMs = switch (System.getenv().getOrDefault("SR_DAY_SPREAD_MS", "0")) {
        case "0" -> 0;
        case "1000" -> 1000;
        default -> throw new IllegalArgumentException("SR_DAY_SPREAD_MS must be 0 or 1000");
    };

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        tx.execute(status -> seed(Instant.parse("2026-12-25T00:00:00Z"), 0, 7));
        db.update("""
                INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
                SELECT synthetic.key('user',n),issuer,'load-'||n,'synthetic '||n,anchor-interval '7 days'
                FROM synthetic.run,generate_series(101,200) n
                """);
        db.update("""
                INSERT INTO personal_tasks(id,owner_id,title,created_at)
                SELECT synthetic.key('entry-task',n*100+k),synthetic.key('user',n),'일정 '||n||'-'||k,anchor-k*interval '1 hour'
                FROM synthetic.run,generate_series(101,200) n,generate_series(1,12) k
                """);
        db.execute("ANALYZE");
        try (var api = new FixtureApi(port, json, provider)) {
            for (int n = 101; n <= 200; n++) {
                var user = api.login(n);
                assertThat(user.owner).isEqualTo(key("user", n));
                users.add(user);
            }
            // Establish a separate authoritative page for every actor. Warm both paths equally.
            measure(api, 0, false);
            measure(api, 0, true);
            for (int round = 1; round <= 6; round++) {
                measure(api, round, round % 2 == 0);
                measure(api, round, round % 2 != 0);
            }
        }
    }

    private void measure(FixtureApi api, int round, boolean combined) throws Exception {
        // The barrier publishes one monotonic origin. Each arrival index gets a distinct
        // deadline, independent of the previous user's service time or scheduling delay.
        long[] origin = new long[1];
        long[] starts = new long[users.size()];
        var lateness = new ConcurrentLinkedQueue<Long>();
        var scheduled = new ConcurrentLinkedQueue<Long>();
        var gate = spreadMs == 0 ? new CyclicBarrier(users.size())
                : new CyclicBarrier(users.size(), () -> origin[0] = System.nanoTime());
        db.execute("SELECT pg_stat_statements_reset()");
        CountingSockets.sent.reset();
        CountingSockets.received.reset();
        body.reset();
        http.clear();
        journey.clear();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> jobs = new ArrayList<>();
            for (var user : users) jobs.add(executor.submit(() -> {
                int slot = gate.await(10, TimeUnit.SECONDS);
                long due = 0;
                if (spreadMs > 0) {
                    due = origin[0] + TimeUnit.MILLISECONDS.toNanos(spreadMs) * slot / users.size();
                    long remaining;
                    while ((remaining = due - System.nanoTime()) > 0) TimeUnit.NANOSECONDS.sleep(remaining);
                }
                long start = System.nanoTime();
                var session = get(api, user, "/api/me", combined);
                var account = combined ? session.path("account") : session;
                var day = combined ? session.path("day") : get(api, user, "/api/today?pagedUnplanned=true", false);
                long end = System.nanoTime();
                journey.add(end - start);
                if (spreadMs > 0) {
                    starts[slot] = start;
                    lateness.add(start - due);
                    scheduled.add(end - due);
                }
                if (combined) assertThat(session.path("viewer").asString()).isEqualTo(user.owner.toString());
                assertThat(account.path("id").asString()).isEqualTo(user.owner.toString());
                assertThat(account.path("today")).isEqualTo(day.path("date"));
                assertThat(day.path("unplannedTasks")).hasSize(12);
                if (round == 0 && !combined) expected.put(user.owner, day);
                else assertThat(day).isEqualTo(expected.get(user.owner));
                return null;
            }));
            for (var task : jobs) task.get(30, TimeUnit.SECONDS);
        }
        assertThat(http).hasSize(combined ? 100 : 200);
        assertThat(journey).hasSize(100);
        if (round == 0) return;
        Map<String,Object> out = new TreeMap<>();
        out.put("round", round);
        out.put("combined", combined);
        out.put("requests", http.size());
        out.put("http95us", p95(http));
        out.put("journey95us", p95(journey));
        if (spreadMs > 0) {
            var bounds = Arrays.stream(starts).summaryStatistics();
            out.put("spreadMs", spreadMs);
            out.put("startSpanUs", (bounds.getMax() - bounds.getMin()) / 1000);
            out.put("late95us", p95(lateness));
            out.put("scheduledJourney95us", p95(scheduled));
        }
        out.put("toDb", CountingSockets.sent.sum());
        out.put("fromDb", CountingSockets.received.sum());
        out.put("body", body.sum());
        out.put("db", db.queryForMap("""
                SELECT sum(calls)::bigint calls,
                       sum(calls) FILTER (WHERE query ILIKE 'SELECT%spring_session%')::bigint reads,
                       sum(calls) FILTER (WHERE query ILIKE 'UPDATE%spring_session%')::bigint writes
                FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                  AND query NOT ILIKE '%pg_stat_statements%'
                """));
        System.out.println("DAYENTRY " + json.writeValueAsString(out));
    }

    private JsonNode get(FixtureApi api, FixtureApi.Session user, String path, boolean combined) throws Exception {
        var request = user.authenticated(path).header("Accept-Encoding","gzip");
        if (combined) request.header("X-Include-Today","1");
        long start = System.nanoTime();
        var result = api.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        http.add(System.nanoTime() - start);
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.headers().firstValue("Cache-Control").orElseThrow()).contains("private","no-store");
        byte[] data = result.body();
        body.add(data.length);
        if ("gzip".equals(result.headers().firstValue("Content-Encoding").orElse(""))) {
            try (var stream = new GZIPInputStream(new ByteArrayInputStream(data))) {
                data = stream.readAllBytes();
            }
        }
        return json.readTree(data);
    }

    private static long p95(Queue<Long> values) {
        return values.stream().sorted().toList().get((values.size()*95+99)/100 - 1) / 1000;
    }
}
