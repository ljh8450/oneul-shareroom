package com.oneul.shareroom.auth;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** Desktop Today with the AI panel, routine, reflection, weekly view and files. Local opt-in only. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class DesktopTrafficTest extends ServiceReliabilityTest {
    private final Queue<Long> latency = new ConcurrentLinkedQueue<>(), journey = new ConcurrentLinkedQueue<>();
    private final LongAdder body = new LongAdder(), fields = new LongAdder();
    private final List<FixtureApi.Session> people = new ArrayList<>();

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        boolean duplicate = switch (System.getenv().getOrDefault("SR_FILES", "")) {
            case "two" -> true;
            case "one" -> false;
            default -> throw new IllegalArgumentException("Set SR_FILES to one or two");
        };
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
                people.add(user);
            }
            System.out.println("SIZES " + json.writeValueAsString(db.queryForList("""
                    SELECT length(attribute_name) AS name_length, min(octet_length(attribute_bytes)) AS smallest,
                           max(octet_length(attribute_bytes)) AS largest, count(*) AS copies
                    FROM spring_session_attributes GROUP BY attribute_name ORDER BY 1,2
                    """)));
            for (int round = 0; round < 4; round++) {
                measure(api, round, duplicate, 0);
                if (round > 0) measure(api, round, duplicate, 1000);
            }
            consentChecks(api);
        }
    }

    private void consentChecks(FixtureApi api) throws Exception {
        db.update("""
                INSERT INTO teams(id,name)
                SELECT synthetic.key('desk-team',n),'team '||n FROM generate_series(0,9) n
                """);
        db.update("""
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                SELECT synthetic.key('desk-member',n),synthetic.key('desk-team',n/10),
                       synthetic.key('user',101+n),CASE WHEN n%10=0 THEN 'LEADER' ELSE 'MEMBER' END,now()
                FROM generate_series(0,99) n
                """);
        db.update("""
                INSERT INTO meetings(id,team_id,title,status)
                SELECT synthetic.key('desk-room',n),synthetic.key('desk-team',n),'meeting '||n,'UNSCHEDULED'
                FROM generate_series(0,9) n
                """);
        List<String> paths = new ArrayList<>();
        for (int n = 0; n < 10; n++) {
            paths.add("/api/teams/" + key("desk-team",n) + "/meetings/"
                    + key("desk-room",n) + "/recording-consent/me");
        }
        for (int round = 0; round < 4; round++) {
            var gate = new CyclicBarrier(100);
            CountingSockets.sent.reset();
            CountingSockets.received.reset();
            body.reset(); fields.reset(); latency.clear();
            try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
                var jobs = new ArrayList<Future<Void>>();
                for (int i = 0; i < 100; i++) {
                    int at = i;
                    jobs.add(exec.submit(() -> {
                        gate.await(10, TimeUnit.SECONDS);
                        var answer = json.readTree(get(api, people.get(at), paths.get(at / 10)));
                        assertThat(answer.path("allowed").asBoolean(true)).isFalse();
                        assertThat(answer.path("ready").asBoolean(true)).isFalse();
                        assertThat(answer.path("policyVersion").asString()).isEqualTo("meeting-audio-v1");
                        return null;
                    }));
                }
                for (var job : jobs) job.get(30, TimeUnit.SECONDS);
            }
            assertThat(latency).hasSize(100);
            System.out.println("CONSENT " + json.writeValueAsString(Map.of(
                    "round",round,"requests",latency.size(),"body",body.sum(),"fields",fields.sum(),
                    "toDb",CountingSockets.sent.sum(),"fromDb",CountingSockets.received.sum(),"api95us",p95(latency))));
        }
    }

    private void measure(FixtureApi api, int round, boolean duplicate, int spread) throws Exception {
        var gate = new CyclicBarrier(100);
        var requests = new ArrayList<>(List.of("/api/inbox/unread-count", "/api/today/live-stages",
                "/api/planner/routine-templates", "/api/planner/days/DATE/routine",
                "/api/planner/reflections/DATE/candidates", "/api/planner/weeks/DATE",
                "/api/ai/planner-targets?date=DATE", "/api/ai/jobs", "/api/files"));
        if (duplicate) requests.add("/api/files");
        CountingSockets.sent.reset();
        CountingSockets.received.reset();
        body.reset(); fields.reset(); latency.clear(); journey.clear();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Void>> jobs = new ArrayList<>();
            for (var user : people) jobs.add(exec.submit(() -> {
                int slot = gate.await(10, TimeUnit.SECONDS);
                Thread.sleep((long) slot * spread / 100);
                long start = System.nanoTime();
                var session = json.readTree(get(api, user, "/api/me"));
                assertThat(session.path("viewer").asString()).isEqualTo(user.owner.toString());
                String date = session.path("day").path("date").asString();
                assertThat(session.path("day").path("unplannedTasks")).hasSize(12);
                // Model a populated page. Cap overlapping requests per viewer to avoid
                // opening a thousand local connections. This is HTTP, not rendering time.
                var permits = new Semaphore(3);
                var children = new ArrayList<Future<byte[]>>();
                for (String path : requests) children.add(exec.submit(() -> {
                    permits.acquire();
                    try { return get(api, user, path.replace("DATE", date)); }
                    finally { permits.release(); }
                }));
                for (var child : children) assertThat(child.get()).isNotEmpty();
                journey.add(System.nanoTime() - start);
                return null;
            }));
            for (var job : jobs) job.get(45, TimeUnit.SECONDS);
        }
        assertThat(latency).hasSize((1 + requests.size()) * 100);
        assertThat(journey).hasSize(100);
        System.out.println("DESKTOP " + json.writeValueAsString(Map.of(
                "round",round,"spread",spread,"requests",latency.size(),"body",body.sum(),"fields",fields.sum(),
                "toDb",CountingSockets.sent.sum(),"fromDb",CountingSockets.received.sum(),
                "api95us",p95(latency),"journey95us",p95(journey))));
    }

    private byte[] get(FixtureApi api, FixtureApi.Session user, String path) throws Exception {
        var request = user.authenticated(path);
        boolean me = path.equals("/api/me");
        if (me) request.header("X-Include-Today", "1");
        else if (!path.endsWith("/recording-consent/me")) request.header("Accept-Encoding", "gzip");
        long start = System.nanoTime();
        var result = api.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        latency.add(System.nanoTime() - start);
        assertThat(result.statusCode()).as(path).isEqualTo(200);
        body.add(result.body().length);
        result.headers().map().forEach((k,v) -> v.forEach(s -> fields.add(k.length()+s.length()+4)));
        return result.body();
    }

    private static long p95(Queue<Long> values) {
        return values.stream().sorted().toList().get((values.size()*95+99)/100 - 1) / 1000;
    }
}
