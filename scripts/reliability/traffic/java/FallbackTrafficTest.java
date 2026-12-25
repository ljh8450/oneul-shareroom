package com.oneul.shareroom.auth;

import java.net.http.HttpResponse;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static java.util.concurrent.TimeUnit.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Two live, independent HTTP fallbacks. Loopback, anonymous fixtures and 4 DB connections only. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class FallbackTrafficTest extends ServiceReliabilityTest {
    private static final int USERS = 100;
    private static final String BADGE = "/api/inbox/unread-count";
    private final List<FixtureApi.Session> users = new ArrayList<>();
    private final JsonNode[] consent = new JsonNode[USERS], badge = new JsonNode[USERS];
    private FixtureApi fixture;
    private ExecutorService pool;
    private boolean upgraded;

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        upgraded = switch (System.getenv().getOrDefault("SR_FALLBACK", "")) {
            case "before" -> false;
            case "after" -> true;
            default -> throw new IllegalStateException("Set SR_FALLBACK to before or after");
        };
        LiveTrafficTest.seedChats(this);
        seedMeetings();
        try (var api = new FixtureApi(port, json, provider);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            fixture = api;
            pool = tasks;
            for (int i = 0; i < USERS; i++) {
                var user = api.login(101 + i);
                assertThat(user.owner).isEqualTo(key("user", 101 + i));
                users.add(user);
            }
            for (boolean meeting : List.of(false, true)) {
                for (int i = 0; i < USERS; i++) {
                    var current = read(meeting, i, null, i, 200);
                    (meeting ? consent : badge)[i] = current;
                    if (meeting) {
                        assertThat(current.path("ready").asBoolean()).isTrue();
                        assertThat(current.path("allowed").asBoolean()).isTrue();
                        assertThat(current.path("epoch").asString()).hasSize(32);
                    } else {
                        assertThat(current.path("viewer").asString()).isEqualTo(users.get(i).owner.toString());
                        assertThat(current.path("notices").asLong(-1)).isZero();
                        assertThat(current.path("interactions").asLong(-1)).isEqualTo(i % 2);
                    }
                }
                measure(meeting, 0, 1);
                for (int run = 1; run <= 3; run++) measure(meeting, run, meeting ? 5 : 4);
                // Reuse a stale hint for every client, so every request must return
                // the full authorized state even during a fallback storm.
                if (upgraded) for (int run = 1; run <= 3; run++)
                    measure(meeting, run, meeting ? 5 : 4, true);
                read(meeting, 0, version(meeting, 0), 1, 401);
                assertThat(read(meeting, 0, "invalid", 0, 200)).isEqualTo((meeting ? consent : badge)[0]);
            }
            // Previously valid hints are never authority. Verify a new snapshot, then revoke membership.
            assertThat(db.update("UPDATE interaction_inbox SET read_at=now() WHERE account_id=? AND kind='FRIEND'",
                    users.get(1).owner)).isOne();
            assertThat(read(false, 1, version(false, 1), 1, 200).get("interactions").asLong()).isZero();
            assertThat(db.update("UPDATE recording_consents SET allowed=false,updated_at=now() WHERE membership_id=?",
                    key("desk-member", 0))).isOne();
            for (int i = 0; i < 10; i++) {
                var value = read(true, i, version(true, i), i, 200);
                assertThat(value.path("ready").asBoolean(true)).isFalse();
                assertThat(value.path("allowed").asBoolean()).isEqualTo(i != 0);
                assertThat(value.get("epoch")).isNotEqualTo(consent[i].get("epoch"));
            }
            assertThat(db.update("UPDATE memberships SET revoked_at=now() WHERE id=?", key("desk-member", 10))).isOne();
            read(true, 10, version(true, 10), 10, 404);
        }
    }

    private void seedMeetings() {
        assertThat(db.update("""
                UPDATE interaction_inbox i SET read_at=now() FROM generate_series(0,49) n
                WHERE i.account_id=synthetic.key('user',101+2*n) AND i.kind='FRIEND'
                """)).isEqualTo(50);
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
        db.update("""
                INSERT INTO recording_consents(meeting_id,membership_id,allowed,policy_version)
                SELECT synthetic.key('desk-room',n/10),synthetic.key('desk-member',n),true,'meeting-audio-v1'
                FROM generate_series(0,99) n
                """);
        db.execute("ANALYZE");
    }

    private String version(boolean meeting, int i) {
        var value = (meeting ? consent : badge)[i];
        return meeting ? value.get("policyVersion").asString() + ":" + value.get("epoch").asString()
                + ":" + value.get("allowed").asBoolean() + ":" + value.get("ready").asBoolean()
                : value.get("notices").asLong() + ":" + value.get("interactions").asLong();
    }

    private HttpResponse<byte[]> request(boolean meeting, int i, String version, int owner) throws Exception {
        String path = !meeting ? BADGE : "/api/teams/" + key("desk-team", i/10)
                + "/meetings/" + key("desk-room", i/10) + "/recording-consent/me";
        var request = users.get(i).authenticated(path);
        if (version != null) request.header("X-Current-View", version);
        if (upgraded || owner != i) request.header("X-Expected-Account", users.get(owner).owner.toString());
        return fixture.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private JsonNode read(boolean meeting, int i, String version, int owner, int status) throws Exception {
        var result = request(meeting, i, version, owner);
        assertThat(result.statusCode()).isEqualTo(status);
        return json.readTree(result.body());
    }

    private void measure(boolean meeting, int run, int waves) throws Exception {
        measure(meeting, run, waves, false);
    }

    private void measure(boolean meeting, int run, int waves, boolean stale) throws Exception {
        Queue<Long> elapsed = new ConcurrentLinkedQueue<>();
        LongAdder fields = new LongAdder(), body = new LongAdder();
        long sent = CountingSockets.sent.sum(), received = CountingSockets.received.sum(), start = System.nanoTime();
        for (int wave = 0; wave < waves; wave++) {
            if (wave > 0) NANOSECONDS.sleep(start + MILLISECONDS.toNanos(wave * (meeting ? 2000 : 500)) - System.nanoTime());
            var gate = new CyclicBarrier(USERS);
            var tasks = new ArrayList<Future<Void>>();
            for (int i = 0; i < USERS; i++) {
                int slot = i;
                tasks.add(pool.submit(() -> {
                    gate.await(10, SECONDS);
                    long tick = System.nanoTime();
                    var hint = upgraded ? version(meeting, slot) : null;
                    if (stale) hint = meeting ? hint.replaceFirst(":true$", ":false") : "1:0";
                    var response = request(meeting, slot, hint, slot);
                    elapsed.add(System.nanoTime() - tick);
                    response.headers().map().forEach((k,v) -> v.forEach(s -> fields.add(k.length()+s.length()+4)));
                    body.add(response.body().length);
                    assertThat(response.headers().firstValue("Cache-Control").orElse("")).contains("no-store");
                    if (upgraded && !stale) {
                        assertThat(response.statusCode()).isEqualTo(204);
                        assertThat(response.headers().firstValue("X-Same-View")).contains("1");
                        assertThat(response.body()).isEmpty();
                    } else {
                        assertThat(response.statusCode()).isEqualTo(200);
                        assertThat(json.readTree(response.body())).isEqualTo((meeting ? consent : badge)[slot]);
                    }
                    return null;
                }));
            }
            for (var task : tasks) task.get(15, SECONDS);
        }
        var times = elapsed.stream().sorted().toList();
        assertThat(times).hasSize(waves*USERS);
        System.out.println((stale ? "STALE " : "FALLBACK ") + json.writeValueAsString(Map.of(
                "phase", meeting ? "consent" : "badge", "upgraded", upgraded,
                "run", run, "requests", times.size(), "p95us", times.get((times.size()*95-1)/100)/1000,
                "toDb", CountingSockets.sent.sum()-sent, "fromDb", CountingSockets.received.sum()-received,
                "body", body.sum(), "fields", fields.sum())));
    }
}
