package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import static java.util.concurrent.TimeUnit.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Only recording permission checks, over loopback. Excludes meeting SSE, audio and AI submissions. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class RecordingTrafficTest extends ServiceReliabilityTest {
    private static final int ROOMS = 10;
    private static final String ORIGIN = "http://localhost:5174";
    private final List<FixtureApi.Session> leaders = new ArrayList<>();
    private final String[] paths = new String[ROOMS], epochs = new String[ROOMS];
    private final Watch[] watches = new Watch[ROOMS];
    private FixtureApi api;
    private ExecutorService workers;
    private boolean after;
    private volatile Phase phase;

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        after = switch (System.getenv().getOrDefault("SR_RECORD", "")) {
            case "before" -> false;
            case "after" -> true;
            default -> throw new IllegalArgumentException("Set SR_RECORD to before or after");
        };
        seedRooms();
        try (var local = new FixtureApi(port, json, provider);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            api = local;
            workers = pool;
            for (int room = 0; room < ROOMS; room++) {
                int id = 101 + room * 10;
                var leader = api.login(id);
                assertThat(leader.owner).isEqualTo(key("user", id));
                leaders.add(leader);
                paths[room] = "/api/teams/" + key("rec-team", room) + "/meetings/" + key("rec-room", room)
                        + "/recording-consent/me";
            }
            try {
                measure("prepare", this::prepare);
                measure("record", this::record);
                measure("stop", () -> {
                    batch(i -> {
                        get(i, false, false);
                        if (after) watches[i].finish();
                    }, false);
                    assertThat(phase.http).hasSize(ROOMS);
                });
                // A second recording checks authorization from scratch, with a new socket and sequence.
                measure("restart", () -> {
                    prepare();
                    Thread.sleep(1000);
                    batch(i -> check(i, 1, false), false);
                });
                revokeOne();
            } finally {
                pool.shutdownNow();
                for (var watch : watches) if (watch != null && watch.socket != null) watch.socket.abort();
            }
        }
    }

    private void seedRooms() {
        tx.execute(status -> seed(Instant.parse("2026-12-25T00:00:00Z"), 0, 7));
        db.update("""
                INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name,created_at)
                SELECT synthetic.key('user',n),issuer,'load-'||n,'synthetic '||n,anchor-interval '7 days'
                FROM synthetic.run,generate_series(101,200) n
                """);
        db.update("""
                INSERT INTO teams(id,name)
                SELECT synthetic.key('rec-team',n),'team '||n FROM generate_series(0,9) n
                """);
        db.update("""
                INSERT INTO memberships(id,team_id,account_id,role,joined_at)
                SELECT synthetic.key('rec-member',n),synthetic.key('rec-team',n/10),
                       synthetic.key('user',101+n),CASE WHEN n%10=0 THEN 'LEADER' ELSE 'MEMBER' END,now()
                FROM generate_series(0,99) n
                """);
        db.update("""
                INSERT INTO meetings(id,team_id,title,status)
                SELECT synthetic.key('rec-room',n),synthetic.key('rec-team',n),'meeting '||n,'UNSCHEDULED'
                FROM generate_series(0,9) n
                """);
        db.update("""
                INSERT INTO recording_consents(meeting_id,membership_id,allowed,policy_version)
                SELECT synthetic.key('rec-room',n/10),synthetic.key('rec-member',n),true,'meeting-audio-v1'
                FROM generate_series(0,99) n
                """);
        db.execute("ANALYZE");
    }

    private void prepare() throws Exception {
        Arrays.fill(epochs, null);
        batch(i -> {
            get(i, false, false);
            get(i, false, false);
            if (after) {
                watches[i] = new Watch();
                watches[i].open(i);
            }
        }, false);
        assertThat(phase.http).hasSize(2 * ROOMS);
        assertThat(phase.upgrade).hasSize(after ? ROOMS : 0);
    }

    private void record() throws Exception {
        long previous = phase.start;
        for (int second = 1; second <= 60; second++) {
            // Avoid catch-up bursts following a slow response. Report elapsed time, including any slippage.
            long due = Math.max(phase.start + SECONDS.toNanos(second), previous + MILLISECONDS.toNanos(725));
            NANOSECONDS.sleep(due - System.nanoTime());
            int seq = second;
            batch(second < 60 ? i -> check(i, seq, false) : null, !after && second % 2 == 0);
            previous = System.nanoTime();
        }
        assertThat(phase.check).hasSize(ROOMS * 59);
        assertThat(phase.panel).hasSize(after ? 0 : ROOMS * 30);
        assertThat(phase.http).hasSize(after ? 0 : ROOMS * 89);
        assertThat(phase.denied.sum()).isZero();
    }

    private void revokeOne() throws Exception {
        // Deliberately not part of the application's PG byte meter, like a change by another instance.
        try (var writer = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())) {
            writer.setAutoCommit(false);
            try (var statement = writer.prepareStatement("""
                    UPDATE recording_consents SET allowed=false, updated_at=clock_timestamp()
                    WHERE meeting_id=? AND membership_id=? AND allowed
                    """)) {
                statement.setObject(1, key("rec-room", 0));
                statement.setObject(2, key("rec-member", 1));
                assertThat(statement.executeUpdate()).isOne();
                writer.commit();
            }
        }
        measure("withdraw", () -> {
            Thread.sleep(1000);
            batch(i -> check(i, 2, i == 0), !after);
            assertThat(phase.denied.sum()).isOne();
            assertThat(phase.check).hasSize(ROOMS);
            if (after) batch(i -> { if (i != 0) watches[i].finish(); }, false);
        });
    }

    private void check(int room, int seq, boolean deny) throws Exception {
        long start = System.nanoTime();
        if (after) watches[room].verify(seq, epochs[room], deny);
        else get(room, false, deny);
        long end = System.nanoTime();
        phase.check.add(end - start);
        if (deny) {
            phase.denied.increment();
            phase.deniedUs = (end - phase.start) / 1000;
        }
    }

    private void get(int room, boolean panel, boolean deny) throws Exception {
        var viewer = leaders.get(room);
        var request = viewer.authenticated(paths[room] + (after ? "?record=1" : ""));
        if (after) request.header("X-Expected-Account", viewer.owner.toString());
        long started = System.nanoTime();
        var response = api.client.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
        long elapsed = System.nanoTime() - started;
        phase.http.add(elapsed);
        if (panel) phase.panel.add(elapsed);
        phase.body.add(response.body().length);
        response.headers().map().forEach((k,v) -> v.forEach(s -> phase.fields.add(k.length() + s.length() + 4)));
        assertThat(response.statusCode()).isEqualTo(200);
        var state = json.readTree(response.body());
        assertThat(state.path("ready").isBoolean()).isTrue();
        assertThat(state.path("ready").asBoolean()).isEqualTo(!deny);
        String epoch = state.path("epoch").asString("");
        assertThat(epoch.matches("[0-9a-f]{32}")).isTrue();
        if (epochs[room] == null) epochs[room] = epoch;
        assertThat(epoch.equals(epochs[room])).isEqualTo(!deny);
    }

    @FunctionalInterface private interface Job { void run(int room) throws Exception; }
    @FunctionalInterface private interface Step { void run() throws Exception; }

    private void batch(Job action, boolean panel) throws Exception {
        var pending = new ArrayList<Future<Void>>();
        for (int i = 0; i < ROOMS; i++) {
            int room = i;
            if (action != null) pending.add(workers.submit(() -> { action.run(room); return null; }));
            if (panel) pending.add(workers.submit(() -> {
                get(room, true, phase.name.equals("withdraw") && room == 0);
                return null;
            }));
        }
        for (var job : pending) job.get(25, SECONDS);
    }

    private final class Watch implements WebSocket.Listener {
        final BlockingQueue<String> replies = new ArrayBlockingQueue<>(4);
        final StringBuilder text = new StringBuilder();
        WebSocket socket;

        void open(int room) throws Exception {
            var viewer = leaders.get(room);
            var cookie = viewer.authenticated(paths[room]).build().headers().firstValue("Cookie").orElseThrow();
            String path = paths[room] + "/watch";
            String host = "127.0.0.1:" + port;
            long started = System.nanoTime();
            socket = api.client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(5))
                    .header("Origin", ORIGIN).header("Cookie", cookie)
                    .buildAsync(URI.create("ws://" + host + path), this).get(10, SECONDS);
            expect("text:ready:" + viewer.owner);
            phase.upgrade.add(System.nanoTime() - started);
            // Java's WebSocket does not expose the 101 headers. Estimate the HTTP/1.1 minimum;
            // never retain session/key bytes. Extra proxy, browser, security and TLS costs are excluded.
            phase.upgradeOut.add(("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\nOrigin: " + ORIGIN
                    + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                    + "Sec-WebSocket-Key: \r\nCookie: \r\n\r\n").length() + 24 + cookie.length());
            phase.upgradeIn.add(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
                    + "Connection: Upgrade\r\nSec-WebSocket-Accept: \r\n\r\n").length() + 28);
        }

        void verify(int seq, String epoch, boolean deny) throws Exception {
            String check = seq + ":" + epoch;
            socket.sendText(check, true).get(5, SECONDS);
            phase.sent(check.length());
            expect(deny ? "close:1008" : "text:ok:" + seq);
        }

        void finish() throws Exception {
            socket.sendClose(1000, "").get(5, SECONDS);
            phase.sent(2);
            expect("close:1000");
        }

        private void expect(String expected) throws Exception {
            assertThat(expected.equals(replies.poll(5, SECONDS))).as("expected recording watch response").isTrue();
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            text.append(part);
            if (text.length() > 100) throw new IllegalStateException("oversized watch frame");
            if (last) {
                var payload = text.toString();
                phase.received(payload.getBytes(StandardCharsets.UTF_8).length);
                replies.add("text:" + payload);
                text.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer bytes, boolean last) {
            throw new IllegalStateException("unexpected binary watch frame");
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            phase.received(2 + reason.getBytes(StandardCharsets.UTF_8).length);
            if (code == 1008) phase.sent(2); // client close reply, estimated without a reason
            replies.add("close:" + code);
            return null;
        }

        @Override public void onError(WebSocket ws, Throwable error) { replies.offer("error"); }
    }

    private void measure(String name, Step step) throws Exception {
        phase = new Phase(name);
        boolean success = false;
        try {
            step.run();
            success = true;
        } finally {
            phase.report(success);
        }
    }

    private final class Phase {
        final String name;
        final long sent = CountingSockets.sent.sum(), received = CountingSockets.received.sum(), start = System.nanoTime();
        final LongAdder body = new LongAdder(), fields = new LongAdder(), upgradeOut = new LongAdder(),
                upgradeIn = new LongAdder(), wsOut = new LongAdder(), wsIn = new LongAdder(),
                sentFrames = new LongAdder(), receivedFrames = new LongAdder(), denied = new LongAdder();
        final Queue<Long> http = new ConcurrentLinkedQueue<>(), panel = new ConcurrentLinkedQueue<>(),
                upgrade = new ConcurrentLinkedQueue<>(), check = new ConcurrentLinkedQueue<>();
        long deniedUs;

        Phase(String name) { this.name = name; }

        // Single, uncompressed frames under 126 bytes. Client masking adds four bytes.
        void sent(int bytes) { sentFrames.increment(); wsOut.add(6 + bytes); }
        void received(int bytes) { receivedFrames.increment(); wsIn.add(2 + bytes); }

        void report(boolean success) throws Exception {
            var data = new LinkedHashMap<String,Object>();
            data.put("variant", after ? "after" : "before");
            data.put("phase", name);
            data.put("durationUs", (System.nanoTime() - start) / 1000);
            data.put("rooms", ROOMS); data.put("leaders", leaders.size());
            data.put("toDb", CountingSockets.sent.sum() - sent);
            data.put("fromDb", CountingSockets.received.sum() - received);
            data.put("getBody", body.sum()); data.put("getFields", fields.sum());
            data.put("wsOut", wsOut.sum()); data.put("wsIn", wsIn.sum());
            data.put("sentFrames", sentFrames.sum()); data.put("receivedFrames", receivedFrames.sum());
            data.put("upgradeOutMin", upgradeOut.sum()); data.put("upgradeInMin", upgradeIn.sum());
            data.put("get", times(http)); data.put("panel", times(panel));
            data.put("upgrade", times(upgrade)); data.put("check", times(check));
            data.put("denied", denied.sum()); data.put("deniedUs", deniedUs);
            data.put("errors", success ? 0 : 1);
            System.out.println("RECORD " + json.writeValueAsString(data));
        }

        private static Map<String,Long> times(Queue<Long> sample) {
            var ordered = sample.stream().sorted().toList();
            int n = ordered.size();
            if (n == 0) return Map.of("count", 0L);
            return Map.of("count", (long)n, "p50us", ordered.get((n-1)/2)/1000,
                    "p95us", ordered.get((95*n+99)/100-1)/1000, "maxUs", ordered.getLast()/1000);
        }
    }
}
