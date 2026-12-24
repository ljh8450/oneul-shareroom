package com.oneul.shareroom.auth;

import java.net.URI;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import tools.jackson.databind.JsonNode;

import static java.util.concurrent.TimeUnit.*;
import static org.assertj.core.api.Assertions.assertThat;

/** Opt-in loopback experiment. Isolate four additional checks per viewer from existing chat costs. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class BadgeTrafficTest extends ServiceReliabilityTest {
    private static final int CLIENTS = 100, WAVES = 4;
    private static final String COUNT = "/api/inbox/unread-count";
    private final List<FixtureApi.Session> users = new ArrayList<>();
    private final Peer[] peers = new Peer[CLIENTS];
    private final String[] tokens = new String[CLIENTS];
    private final long[] sent = new long[CLIENTS / 2];
    private final Queue<String> failures = new ConcurrentLinkedQueue<>();
    private volatile boolean stopping;
    private boolean after;
    private FixtureApi api;
    private ExecutorService workers;
    private Phase phase;
    private long extraReady;

    private String room(int slot) { return "/api/friends/" + key("live-pair", slot / 2) + "/chat"; }

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        after = switch (System.getenv().getOrDefault("SR_BADGE", "")) {
            case "before" -> false;
            case "after" -> true;
            default -> throw new IllegalArgumentException("Set SR_BADGE to before or after");
        };
        LiveTrafficTest.seedChats(this);
        // Every pair starts with distinct totals. Replacing an unread event must not increment it.
        assertThat(db.update("""
                UPDATE interaction_inbox i SET read_at=now() FROM generate_series(0,49) n
                WHERE i.account_id=synthetic.key('user',101+2*n) AND i.kind='FRIEND'
                """)).isEqualTo(50);
        try (var fixture = new FixtureApi(port, json, provider);
             var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            api = fixture;
            workers = pool;
            for (int i = 0; i < CLIENTS; i++) {
                var user = api.login(101 + i);
                assertThat(user.owner).isEqualTo(key("user", 101 + i));
                users.add(user);
                tokens[i] = user.get("csrf", "/api/csrf").get("token").asString();
                peers[i] = new Peer(i);
            }
            try {
                measure("open", 0, () -> parallel(CLIENTS, i -> peers[i].open()));
                extraReady = phase.extraReady.sum();
                measure("reference", 0, () -> parallel(CLIENTS, i -> get(i, i % 2)));
                measure("warm", 0, () -> wave(0));
                for (int run = 1; run <= 3; run++) {
                    fourChecks("simultaneous", run, 0);
                    fourChecks("spread", run, 10);
                }
                // Exactly one chat delivery and one check per socket. Neither may displace the other.
                measure("mixed", 0, () -> {
                    Thread.sleep(350);
                    parallel(CLIENTS + CLIENTS / 2, i -> {
                        if (i < CLIENTS) check(i, i % 2);
                        else post(2 * (i - CLIENTS));
                    });
                    verifyMessages(0);
                });
                // Reverse the authors. The previously read half now has an unread message.
                measure("changed", 0, () -> {
                    parallel(CLIENTS / 2, i -> post(2 * i + 1));
                    verifyMessages(1);
                    Thread.sleep(350);
                    parallel(CLIENTS, i -> check(i, 1));
                });
                measure("reference", 1, () -> parallel(CLIENTS, i -> get(i, 1)));
                for (var peer : peers) assertThat(peer.inbox).isEmpty();
            } finally {
                stopping = true;
                pool.shutdownNow();
                for (var peer : peers) if (peer.socket != null) peer.socket.abort();
            }
        }
    }

    private void fourChecks(String label, int run, int spacingMs) throws Exception {
        measure(label, run, () -> {
            for (int n = 0; n < WAVES; n++) wave(spacingMs);
            assertThat(phase.checks).hasSize(CLIENTS * WAVES);
            assertThat(phase.http.sum()).isEqualTo(after ? 0 : CLIENTS * WAVES);
            assertThat(phase.badgeReplies.sum()).isEqualTo(after ? CLIENTS * WAVES : 0);
        });
    }

    private void wave(int spacingMs) throws Exception {
        Thread.sleep(350); // even the last reply precedes the next request by more than 300 ms
        parallel(CLIENTS, i -> {
            if (spacingMs > 0) Thread.sleep((long)i * spacingMs);
            check(i, i % 2);
        });
    }

    private void check(int i, int expected) throws Exception {
        long start = System.nanoTime();
        if (after) peers[i].badge(expected, start + MILLISECONDS.toNanos(1500));
        else get(i, expected);
        phase.checks.add(System.nanoTime() - start);
    }

    private void get(int i, int expected) throws Exception {
        var request = users.get(i).authenticated(COUNT).build();
        var response = api.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        phase.http(response, 200);
        var result = json.readTree(response.body());
        assertThat(users.get(i).owner.toString().equals(result.path("viewer").asString(""))).isTrue();
        assertThat(result.path("notices").asLong(-1)).isZero();
        assertThat(result.path("interactions").asLong(-1)).isEqualTo(expected);
    }

    private void post(int i) throws Exception {
        var request = users.get(i).authenticated(room(i))
                .header("X-Expected-Account", users.get(i).owner.toString()).header("X-CSRF-TOKEN", tokens[i])
                .header("Idempotency-Key", key("badge-post", i).toString()).header("Content-Type", "application/json")
                .POST(java.net.http.HttpRequest.BodyPublishers.ofString("{\"body\":\"동시 확인 " + i + "\"}")).build();
        long started = System.nanoTime();
        sent[i / 2] = started;
        var response = api.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        phase.posts.add(System.nanoTime() - started);
        phase.http(response, 204);
    }

    private void verifyMessages(int parity) throws Exception {
        parallel(CLIENTS, i -> {
            var frame = peers[i].take("message", System.nanoTime() + SECONDS.toNanos(5));
            var row = frame.data.path("message");
            int author = i / 2 * 2 + parity;
            assertThat(row.path("body").asString("")).isEqualTo("동시 확인 " + author);
            assertThat(row.path("mine").isBoolean() && row.path("mine").asBoolean() == (i == author)).isTrue();
            if (i != author) phase.delivery.add(frame.at - sent[i / 2]);
        });
        assertThat(phase.delivery).hasSize(CLIENTS / 2);
    }

    private record Frame(JsonNode data, long at, int bytes) {}

    private final class Peer implements WebSocket.Listener {
        final int slot;
        final BlockingQueue<Frame> inbox = new ArrayBlockingQueue<>(4);
        final StringBuilder buffer = new StringBuilder();
        WebSocket socket;
        int sequence;
        Frame pendingMessage;

        Peer(int slot) { this.slot = slot; }

        void open() throws Exception {
            var user = users.get(slot);
            var cookie = user.authenticated(room(slot)).build().headers().firstValue("Cookie").orElseThrow();
            long start = System.nanoTime();
            socket = api.client.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(10))
                    .header("Origin", "http://localhost:5174").header("Cookie", cookie)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + room(slot) + "/live"), this).get(15, SECONDS);
            var ready = take("ready", start + SECONDS.toNanos(20));
            phase.opens.add(ready.at - start);
            assertThat(user.owner.toString().equals(ready.data.path("viewer").asString(""))).isTrue();
            assertThat(ready.data.path("badge").asBoolean(false)).isEqualTo(after);
            if (after) {
                // Both compact ready frames are under 126 bytes, so framing overhead is identical.
                var original = (tools.jackson.databind.node.ObjectNode) ready.data.deepCopy();
                original.remove("badge");
                int difference = ready.bytes - json.writeValueAsBytes(original).length;
                assertThat(difference).isEqualTo(",\"badge\":true".length());
                phase.extraReady.add(difference);
            }
        }

        void badge(int expected, long deadline) throws Exception {
            String query = "badge:" + (++sequence);
            socket.sendText(query, true).get(1500, MILLISECONDS);
            phase.wsOut.add(query.length() + 6); // small ASCII payload, client mask and short frame header
            var reply = take("badge", deadline).data;
            assertThat(reply.size()).isEqualTo(3);
            assertThat(reply.path("seq").isIntegralNumber() && reply.path("seq").asLong() == sequence).isTrue();
            assertThat(reply.path("count").isIntegralNumber() && reply.path("count").asLong() == expected).isTrue();
            phase.badgeReplies.increment();
        }

        Frame take(String type, long deadline) throws Exception {
            if (type.equals("message") && pendingMessage != null) {
                var frame = pendingMessage;
                pendingMessage = null;
                return frame;
            }
            while (true) {
                var frame = inbox.poll(deadline - System.nanoTime(), NANOSECONDS);
                if (frame == null || frame.at > deadline) throw new TimeoutException("Late or absent " + type);
                phase.wsPayload.add(frame.bytes);
                phase.wsIn.add(frame.bytes + (frame.bytes < 126 ? 2 : 4));
                String actual = frame.data.path("type").asString("");
                if (actual.equals(type)) return frame;
                if (!type.equals("badge") || !actual.equals("message") || pendingMessage != null)
                    throw new AssertionError("Unexpected chat frame");
                pendingMessage = frame;
            }
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence part, boolean last) {
            buffer.append(part);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                // Existing heartbeat overhead is already included by live.py.
                if (!text.equals(".")) inbox.add(new Frame(json.readTree(text), System.nanoTime(),
                        text.getBytes(StandardCharsets.UTF_8).length));
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
            if (!stopping) failures.add("close:" + code);
            return null;
        }
        @Override public void onError(WebSocket ws, Throwable error) {
            if (!stopping) failures.add("transport");
        }
    }

    @FunctionalInterface private interface Job { void run(int index) throws Exception; }
    @FunctionalInterface private interface Step { void run() throws Exception; }

    private void parallel(int count, Job job) throws Exception {
        var gate = new CyclicBarrier(count);
        var jobs = new ArrayList<Future<Void>>();
        for (int i = 0; i < count; i++) {
            int slot = i;
            jobs.add(workers.submit(() -> {
                gate.await(10, SECONDS);
                job.run(slot);
                return null;
            }));
        }
        Throwable first = null;
        for (var task : jobs) {
            try { task.get(30, SECONDS); }
            catch (ExecutionException error) {
                phase.errors++;
                if (first == null) first = error.getCause();
            }
        }
        if (first != null) throw new AssertionError("Badge lab operation failed", first);
        if (!failures.isEmpty()) throw new AssertionError("Unexpected socket failure: " + failures.peek());
    }

    private void measure(String name, int run, Step step) throws Exception {
        phase = new Phase();
        boolean success = false;
        try {
            step.run();
            success = true;
        } finally {
            phase.report(name, run, success);
        }
    }

    private final class Phase {
        final long start = System.nanoTime(), sentAtStart = CountingSockets.sent.sum(), receivedAtStart = CountingSockets.received.sum();
        final LongAdder body = new LongAdder(), fields = new LongAdder(), http = new LongAdder(),
                wsIn = new LongAdder(), wsOut = new LongAdder(), wsPayload = new LongAdder(),
                badgeReplies = new LongAdder(), extraReady = new LongAdder();
        final Queue<Long> checks = new ConcurrentLinkedQueue<>(), posts = new ConcurrentLinkedQueue<>(),
                delivery = new ConcurrentLinkedQueue<>(), opens = new ConcurrentLinkedQueue<>();
        int errors;

        void http(HttpResponse<byte[]> result, int status) {
            http.increment();
            body.add(result.body().length);
            result.headers().map().forEach((k,v) -> v.forEach(s -> fields.add(k.length() + s.length() + 4)));
            assertThat(result.statusCode()).isEqualTo(status);
        }

        void report(String name, int run, boolean success) throws Exception {
            long toDb = CountingSockets.sent.sum() - sentAtStart, fromDb = CountingSockets.received.sum() - receivedAtStart;
            var data = new LinkedHashMap<String,Object>();
            data.put("variant", after ? "after" : "before");
            data.put("phase", name); data.put("run", run); data.put("users", CLIENTS);
            data.put("durationUs", (System.nanoTime() - start) / 1000);
            data.put("toDb", toDb); data.put("fromDb", fromDb);
            data.put("http", http.sum()); data.put("body", body.sum()); data.put("responseFields", fields.sum());
            data.put("wsIn", wsIn.sum()); data.put("wsOut", wsOut.sum()); data.put("wsPayload", wsPayload.sum());
            data.put("extraReady", extraReady.sum()); data.put("badgeReplies", badgeReplies.sum());
            data.put("open", times(opens)); data.put("checks", times(checks));
            data.put("posts", times(posts)); data.put("delivery", times(delivery));
            data.put("errors", success ? 0 : Math.max(1, errors)); data.put("socketFailures", failures.size());
            if (success && (name.equals("simultaneous") || name.equals("spread"))) {
                // Delta only. live.py counts one initial connection plus three hourly reconnects per day.
                long readyCost = BadgeTrafficTest.this.extraReady * 4 * 31;
                long rounds = 36L * 31;
                data.put("zeroWeb31", readyCost);
                data.put("zeroDb31", 0);
                data.put("fourWeb31", readyCost + (toDb + body.sum() + fields.sum() + wsIn.sum()) * rounds);
                data.put("fourDb31", fromDb * rounds);
            }
            System.out.println("BADGE " + json.writeValueAsString(data));
        }

        private static Map<String,Long> times(Queue<Long> values) {
            var v = values.stream().sorted().toList();
            int n = v.size();
            if (n == 0) return Map.of("count", 0L);
            return Map.of("count", (long)n, "p50us", v.get((n-1)/2)/1000, "p95us", v.get((n*95+99)/100-1)/1000,
                    "p99us", v.get((n*99+99)/100-1)/1000, "maxUs", v.getLast()/1000);
        }
    }
}
