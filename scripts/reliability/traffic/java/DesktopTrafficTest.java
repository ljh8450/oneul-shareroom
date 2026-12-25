package com.oneul.shareroom.auth;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.node.ObjectNode;

import static org.assertj.core.api.Assertions.assertThat;

/** Desktop Today with the AI panel, routine, reflection, weekly view and files. Local opt-in only. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class DesktopTrafficTest extends ServiceReliabilityTest {
    private final Queue<Long> latency = new ConcurrentLinkedQueue<>(), journey = new ConcurrentLinkedQueue<>();
    private final LongAdder body = new LongAdder(), fields = new LongAdder();
    private final List<FixtureApi.Session> people = new ArrayList<>();
    private final Map<String,Queue<Long>> routes = new ConcurrentHashMap<>();
    private final AtomicInteger errors = new AtomicInteger();
    private final String mode = System.getenv().getOrDefault("SR_ROUTINE", "legacy");
    private static final String PANELS = "/api/today/panels?date=";
    private record PanelSample(String viewer, String date, byte[] data, boolean gzip) {}
    private final Queue<PanelSample> samples = new ConcurrentLinkedQueue<>();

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
        assertThat(mode).isIn("legacy", "split", "combined", "panels");
        if (!mode.equals("legacy")) db.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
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
            if (mode.equals("legacy")) {
                for (int round = 0; round < 4; round++) {
                    measure(api, round, duplicate, 0, 100);
                    if (round > 0) measure(api, round, duplicate, 1000, 100);
                }
                consentChecks(api);
            } else {
                assertThat(duplicate).isFalse();
                measure(api, 0, false, 0, 100);
                for (int round = 1; round <= 3; round++) {
                    for (int n : List.of(10,30,50,100)) measure(api, round, false, 0, n);
                    measure(api, round, false, 1000, 100);
                    measure(api, round, false, 5000, 100);
                }
                if (mode.equals("panels")) verifyPanels(api);
            }
        }
    }

    // These 100 viewers have identical auxiliary data apart from their IDs. Compare
    // every response after the timed runs so reference reads cannot warm the baseline.
    private void verifyPanels(FixtureApi api) throws Exception {
        var viewer = people.getFirst();
        var paths = requests("combined", false);
        var names = List.of("badge", "stages", "routine", "reflection", "week", "targets", "jobs", "files");
        assertThat(paths).hasSize(names.size());
        var references = new HashMap<String,ObjectNode>();
        var viewers = new HashSet<String>();
        int mismatches = 0;
        for (var sample : samples) {
            var reference = references.get(sample.date);
            if (reference == null) {
                reference = json.createObjectNode().put("date", sample.date);
                for (int i = 0; i < paths.size(); i++) {
                    String path = paths.get(i).replace("DATE", sample.date);
                    var request = viewer.authenticated(path).header("X-Expected-Account", viewer.owner.toString());
                    var result = api.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
                    assertThat(result.statusCode()).as(path).isEqualTo(200);
                    reference.set(names.get(i), json.readTree(result.body()));
                }
                assertThat(reference.path("badge").path("viewer").asString()).isEqualTo(viewer.owner.toString());
                references.put(sample.date, reference);
            }
            var expected = reference.deepCopy().put("viewer", sample.viewer);
            ((ObjectNode) expected.path("badge")).put("viewer", sample.viewer);
            if (!expected.equals(json.readTree(decode(sample.data, sample.gzip)))) mismatches++;
            viewers.add(sample.viewer);
        }
        assertThat(viewers).hasSize(people.size());
        System.out.println("PANEL_CHECK " + json.writeValueAsString(Map.of(
                "samples", samples.size(), "viewers", viewers.size(), "referenceRequests", references.size() * names.size(),
                "dates", references.size(), "errors", mismatches)));
        assertThat(mismatches).as("bundled responses differing from the eight individual reads").isZero();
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

    private static List<String> requests(String variant, boolean duplicate) {
        if (variant.equals("panels")) return List.of(PANELS + "DATE");
        var requests = new ArrayList<>(List.of("/api/inbox/unread-count", "/api/today/live-stages",
                "/api/planner/routine-templates", "/api/planner/days/DATE/routine",
                "/api/planner/reflections/DATE/candidates", "/api/planner/weeks/DATE",
                "/api/ai/planner-targets?date=DATE", "/api/ai/jobs", "/api/files"));
        if (duplicate) requests.add("/api/files");
        if (variant.equals("combined")) {
            requests.remove("/api/planner/routine-templates");
            requests.replaceAll(path -> path.endsWith("/routine") ? path+"?includeTemplates=1" : path);
        }
        return requests;
    }

    private void measure(FixtureApi api, int round, boolean duplicate, int spread, int count) throws Exception {
        var gate = new CyclicBarrier(count);
        var requests = requests(mode, duplicate);
        int previousSamples = samples.size();
        if (!mode.equals("legacy")) db.execute("SELECT pg_stat_statements_reset()");
        var pool = db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getHikariPoolMXBean();
        var waiting = new AtomicInteger();
        errors.set(0);
        routes.clear();
        CountingSockets.sent.reset();
        CountingSockets.received.reset();
        body.reset(); fields.reset(); latency.clear(); journey.clear();
        try (var sampler = Executors.newSingleThreadScheduledExecutor();
             var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            if (!mode.equals("legacy")) sampler.scheduleAtFixedRate(
                    () -> waiting.accumulateAndGet(pool.getThreadsAwaitingConnection(), Math::max),
                    0, 10, TimeUnit.MILLISECONDS);
            List<Future<Void>> jobs = new ArrayList<>();
            for (var user : people.subList(0,count)) jobs.add(exec.submit(() -> {
                int slot = gate.await(10, TimeUnit.SECONDS);
                Thread.sleep((long) slot * spread / count);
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
        } catch (Exception | AssertionError failure) {
            System.out.println("PANEL_FAILURE " + json.writeValueAsString(Map.of(
                    "variant", mode, "round", round, "people", count, "spread", spread,
                    "httpErrors", errors.get(), "responses", latency.size())));
            throw failure;
        }
        assertThat(latency).hasSize((1 + requests.size()) * count);
        assertThat(journey).hasSize(count);
        if (mode.equals("panels")) assertThat(samples.size() - previousSamples).isEqualTo(count);
        if (!mode.equals("legacy")) {
            Map<String,Object> stats = new TreeMap<>();
            Map<String,Long> results = new TreeMap<>();
            routes.forEach((name,times) -> {
                assertThat(times).hasSize(count);
                results.put(name, p95(times));
            });
            assertThat(results).hasSize(requests.size()+1);
            stats.put("paths95us",results);
            stats.put("waiters",waiting.get());
            stats.put("variant",mode);
            stats.put("people",count);
            stats.put("spread",spread);
            stats.put("round",round);
            stats.put("api95us",p95(latency));
            stats.put("journey95us",p95(journey));
            stats.put("requests",latency.size());
            stats.put("errors",errors.get());
            stats.put("toDb",CountingSockets.sent.sum());
            stats.put("fromDb",CountingSockets.received.sum());
            stats.put("body",body.sum());
            stats.put("fields",fields.sum());
            stats.put("db",db.queryForMap("""
                    SELECT sum(calls)::bigint calls, sum(rows)::bigint rows,
                           round(sum(total_exec_time)*1000)::bigint execus
                    FROM pg_stat_statements WHERE dbid=(SELECT oid FROM pg_database WHERE datname=current_database())
                      AND query NOT ILIKE '%pg_stat_statements%'
                    """));
            System.out.println("PANELS " + json.writeValueAsString(stats));
            return;
        }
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
        boolean panels = path.startsWith(PANELS);
        if (panels || path.contains("?includeTemplates=")) request.header("X-Expected-Account",user.owner.toString());
        long start = System.nanoTime();
        HttpResponse<byte[]> result;
        try {
            result = api.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (java.io.IOException | InterruptedException failure) {
            errors.incrementAndGet();
            throw failure;
        }
        long nanos = System.nanoTime() - start;
        latency.add(nanos);
        if (!mode.equals("legacy")) {
            String label = path.replaceAll("[0-9]{4}-[0-9]{2}-[0-9]{2}", "DATE");
            routes.computeIfAbsent(label, ignored -> new ConcurrentLinkedQueue<>()).add(nanos);
        }
        if (result.statusCode() != 200) errors.incrementAndGet();
        assertThat(result.statusCode()).as(path).isEqualTo(200);
        body.add(result.body().length);
        result.headers().map().forEach((k,v) -> v.forEach(s -> fields.add(k.length()+s.length()+4)));
        if (me && mode.equals("panels")) assertThat(result.headers().firstValue("X-Today-Panels")).contains("1");
        boolean gzip = result.headers().firstValue("Content-Encoding").orElse("").equalsIgnoreCase("gzip");
        if (panels) {
            assertThat(result.headers().firstValue("Cache-Control").orElseThrow()).contains("private", "no-store");
            samples.add(new PanelSample(user.owner.toString(), path.substring(PANELS.length()), result.body(), gzip));
        }
        if (path.contains("?includeTemplates=")) {
            var routine = json.readTree(decode(result.body(), gzip));
            assertThat(routine.has("templateId")).isTrue();
            assertThat(routine.path("entries").isArray()).isTrue();
            assertThat(routine.path("templates").isArray()).isTrue();
            assertThat(routine.path("templates")).isEmpty();
        }
        return result.body();
    }

    private static byte[] decode(byte[] data, boolean gzip) throws java.io.IOException {
        if (!gzip) return data;
        try (var input = new java.util.zip.GZIPInputStream(new java.io.ByteArrayInputStream(data))) {
            return input.readAllBytes();
        }
    }

    private static long p95(Queue<Long> values) {
        return values.stream().sorted().toList().get((values.size()*95+99)/100 - 1) / 1000;
    }
}
