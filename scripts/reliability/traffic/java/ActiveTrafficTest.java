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

/** Replay identical user intent at accelerated logical time, keeping ten independent HTTP sessions. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class ActiveTrafficTest extends ServiceReliabilityTest {
    private static final int[] PEOPLE = {1,2,3,4,5,6,7,8,9,12};
    private final boolean improved = switch (System.getenv().getOrDefault("SR_VARIANT", "")) {
        case "before" -> false;
        case "after" -> true;
        default -> throw new IllegalArgumentException("Set SR_VARIANT to before or after");
    };
    private final List<FixtureApi.Session> users = new ArrayList<>();
    private final LongAdder requests = new LongAdder(), compressed = new LongAdder(), bytes = new LongAdder();
    private FixtureApi api;
    private static String chat(int i) { return "/api/friends/" + key("pair",i / 2) + "/chat"; }

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost","127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()",String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        tx.execute(status -> seed(Instant.parse("2026-12-25T00:00:00Z"),0,7));
        for (int p = 0; p < 5; p++) {
            db.update("""
                    INSERT INTO friendships(id,sender,recipient,created_at,accepted_at)
                    VALUES(?,?,?,now()-interval '2 days',now()-interval '1 day')
                    """, key("pair",p), key("user",PEOPLE[p*2]), key("user",PEOPLE[p*2+1]));
            db.update("""
                    INSERT INTO friend_chat_messages(id,friendship_id,author_id,body,created_at)
                    SELECT synthetic.key('sample',?+n),?,CASE WHEN n%2=0 THEN ? ELSE ? END,
                    '오늘 회의 자료 '||n||'번을 확인해 주세요.', timestamp '2026-12-25 00:00:00'+n*interval '1 second'
                    FROM generate_series(1,35) n ORDER BY n
                    """,p*100,key("pair",p),key("user",PEOPLE[p*2]),key("user",PEOPLE[p*2+1]));
        }
        db.execute("ANALYZE");
        assertThat(CountingSockets.sent.sum()).isPositive();
        try (var fixture = new FixtureApi(port,json,provider)) {
            api = fixture;
            for (int n : PEOPLE) {
                var user = api.login(n);
                assertThat(user.owner).isEqualTo(key("user",n));
                users.add(user);
            }
            // Warm all routes and confirm the uncompressed and negotiated responses agree.
            for (int i=0; i<10; i++) {
                for (String path : List.of(chat(i),"/api/friends","/api/today/live-stages",
                        "/api/inbox/unread-count","/api/planner/tasks","/api/today?pagedUnplanned=true")) {
                    var plain = users.get(i).get("plain",path);
                    assertThat(get(i,path)).isEqualTo(plain);
                }
            }
            assertThat(compressed.sum() > 0).isEqualTo(improved);
            for (int run=1; run<=3; run++) {
                measure(run,"entry",1,i -> {
                    get(i,"/api/today?pagedUnplanned=true");
                    get(i,"/api/planner/tasks");
                });
                measure(run,"friends",180,i -> poll(i,"/api/friends",12,60));
                measure(run,"stages",180,i -> poll(i,"/api/today/live-stages",10,60));
                measure(run,"badge",180,i -> poll(i,"/api/inbox/unread-count",60,180));
                measure(run,"quiet",180,i -> quiet(i,180));
                busy(run);
                measure(run,"longQuiet",600,i -> quiet(i,600));
            }
        }
    }

    private JsonNode get(int i,String path) throws Exception {
        var req = users.get(i).authenticated(path).header("Accept-Encoding","gzip, deflate, br").build();
        var res = api.client.send(req, HttpResponse.BodyHandlers.ofByteArray());
        assertThat(res.statusCode()).as(path).isEqualTo(200);
        assertThat(res.headers().firstValue("cache-control").orElse("")).contains("no-store");
        requests.increment();
        byte[] body = res.body();
        bytes.add(body.length);
        if (res.headers().firstValue("content-encoding").orElse("").equals("gzip")) {
            compressed.increment();
            try (var gzip = new GZIPInputStream(new ByteArrayInputStream(body))) { body = gzip.readAllBytes(); }
        }
        return json.readTree(body);
    }

    private void poll(int i,String path,int first,int max) throws Exception {
        int delay = first;
        JsonNode last = null;
        for (int t=0; t<180000;) {
            var result = get(i,path);
            if (last != null) assertThat(result).isEqualTo(last);
            if (improved && last != null) delay = Math.min(delay*2,max);
            t += delay*1000 + (improved || first==12 ? 100 : 0);
            last = result;
        }
    }

    private void quiet(int i,int seconds) throws Exception {
        long latest = 0;
        int delay = 2400, fullAt = 0;
        for (int t=0; t<seconds*1000;) {
            boolean full = !improved || t >= fullAt;
            var page = get(i,chat(i) + (full ? "" : "?after="+latest));
            assertThat(page.get("viewer").asString()).isEqualTo(users.get(i).owner.toString());
            var rows = page.get("items");
            assertThat(rows.size()).isEqualTo(full ? 30 : 0);
            if (full) {
                long seq = rows.get(0).get("sequence").asLong();
                if (latest!=0) assertThat(seq).isEqualTo(latest);
                latest = seq;
                fullAt = t + 60000;
            }
            if (improved && t>0) delay = t >= 60000 ? 24000 : Math.min(delay*2,12000);
            t += delay + 100;
        }
    }

    // A write in each pair before each read. Both peers must see the exact new message once.
    private void busy(int run) throws Exception {
        long[] latest = new long[10];
        for (int i=0; i<10; i++) latest[i]=get(i,chat(i)).get("items").get(0).get("sequence").asLong();
        var barrier = new CyclicBarrier(10);
        measure(run,"busy",20,i -> {
            for (int n=0; n<8; n++) {
                String text = "자료 " + run + "-" + n + " 확인했습니다.";
                if (i%2 == n%2) {
                    users.get(i).exchange("send","POST",chat(i),key("write",run*1000+n*10+i),
                            "{\"body\":\""+text+"\"}",204);
                    requests.increment();
                }
                barrier.await(15,TimeUnit.SECONDS);
                var rows = get(i,chat(i)+(improved ? "?after="+latest[i] : "")).get("items");
                assertThat(rows.size()).isEqualTo(improved ? 1 : 30);
                assertThat(rows.get(0).get("body").asString()).isEqualTo(text);
                assertThat(rows.get(0).get("sequence").asLong()).isGreaterThan(latest[i]);
                latest[i]=rows.get(0).get("sequence").asLong();
                barrier.await(15,TimeUnit.SECONDS);
            }
        });
    }

    interface Action { void run(int user) throws Exception; }
    private void measure(int run,String name,int seconds,Action action) throws Exception {
        requests.reset(); compressed.reset(); bytes.reset();
        CountingSockets.sent.reset(); CountingSockets.received.reset();
        try (var executor=Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CyclicBarrier(10);
            var jobs = new ArrayList<Future<?>>();
            for (int n=0; n<10; n++) {
                int i=n;
                jobs.add(executor.submit(() -> { ready.await(10, TimeUnit.SECONDS); action.run(i); return null; }));
            }
            for (var job : jobs) job.get(90,TimeUnit.SECONDS);
        }
        assertThat(CountingSockets.sent.sum()).isPositive();
        assertThat(CountingSockets.received.sum()).isPositive();
        System.out.println("TRAFFIC "+json.writeValueAsString(Map.of("run",run,"profile",name,
                "seconds",seconds,"requests",requests.sum(),"gzip",compressed.sum(),"body",bytes.sum(),
                "toDb",CountingSockets.sent.sum(),"fromDb",CountingSockets.received.sum())));
    }
}
