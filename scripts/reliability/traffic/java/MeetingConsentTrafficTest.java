package com.oneul.shareroom.auth;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpResponse;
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

/** Loopback only. 100 approved viewers, 10 independent meetings, no capture or provider traffic. */
@TestPropertySource(properties = {
        "spring.datasource.hikari.data-source-properties[socketFactory]=com.oneul.shareroom.auth.CountingSockets"
})
class MeetingConsentTrafficTest extends ServiceReliabilityTest {
    private static final int PEOPLE = 100, ROOM_SIZE = 10, WINDOW_SECONDS = 30;
    private final List<FixtureApi.Session> viewers = new ArrayList<>();
    private final List<String> rooms = new ArrayList<>();
    private final String[] epochs = new String[PEOPLE];
    private final Queue<InputStream> connections = new ConcurrentLinkedQueue<>();
    private final Queue<Throwable> failures = new ConcurrentLinkedQueue<>();
    private record Notice(int slot, long readAt) {}
    private final BlockingQueue<Notice> changed = new LinkedBlockingQueue<>();
    private volatile boolean stopping;
    private volatile Phase phase;
    private boolean after;

    @Override @Test
    void verifySyntheticWorkload() throws Exception {
        assertThat(DB.getHost()).isIn("localhost", "127.0.0.1");
        assertThat(db.queryForObject("SELECT current_database()", String.class)).isEqualTo("oneul_synthetic");
        assertThat(provider.origin()).startsWith("http://127.0.0.1:");
        assertThat(db.getDataSource().unwrap(com.zaxxer.hikari.HikariDataSource.class).getMaximumPoolSize()).isEqualTo(4);
        assertThat(System.getenv("SHAREROOM_RELIABILITY")).isEqualTo("streams");
        after = switch (System.getenv().getOrDefault("SR_CONSENT", "")) {
            case "before" -> false;
            case "after" -> true;
            default -> throw new IllegalArgumentException("Set SR_CONSENT to before or after");
        };
        seedRooms();
        try (var api = new FixtureApi(port, json, provider);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int n = 101; n <= 200; n++) {
                var viewer = api.login(n);
                assertThat(viewer.owner).isEqualTo(key("user", n));
                viewers.add(viewer);
            }
            // A separate, unmetered Testcontainers connection models a different writer.
            try (var writer = DriverManager.getConnection(DB.getJdbcUrl(), DB.getUsername(), DB.getPassword())) {
                writer.setAutoCommit(false);
                try (var update = writer.prepareStatement("""
                        UPDATE recording_consents SET allowed=false, updated_at=clock_timestamp()
                        WHERE meeting_id=? AND membership_id=? AND allowed
                        """)) {
                    update.setObject(1, key("desk-room", 0));
                    update.setObject(2, key("desk-member", 0));
                    open(api, tasks);
                    steady(api, tasks);
                    assertThat(update.executeUpdate()).isOne();
                    phase = new Phase("withdraw");
                    writer.commit();
                    long committed = System.nanoTime();
                    phase.commitUs = (committed - phase.start) / 1000;
                    withdraw(api, tasks, committed);
                }
            } finally {
                stopping = true;
                tasks.shutdownNow();
                for (var stream : connections) stream.close();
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
        for (int n = 0; n < PEOPLE / ROOM_SIZE; n++) {
            rooms.add("/api/teams/" + key("desk-team", n) + "/meetings/" + key("desk-room", n));
        }
    }

    private void open(FixtureApi api, ExecutorService tasks) throws Exception {
        phase = new Phase("open");
        var initial = new CountDownLatch(PEOPLE);
        for (int i = 0; i < PEOPLE; i++) {
            int slot = i;
            tasks.execute(() -> {
                try {
                    listen(api, slot, initial);
                } catch (Throwable failure) {
                    if (!stopping) failures.add(failure);
                }
            });
        }
        long deadline = System.nanoTime() + SECONDS.toNanos(20);
        while (!initial.await(100, MILLISECONDS)) {
            healthy();
            assertThat(System.nanoTime()).isLessThan(deadline);
        }
        poll(api, tasks, 0);
        phase.finish();
        assertThat(phase.ready.sum()).isEqualTo(PEOPLE);
        assertThat(phase.check.sum()).isEqualTo(after ? PEOPLE : 0);
        assertThat(CountingSockets.received.sum() - phase.received).isPositive();
    }

    private void steady(FixtureApi api, ExecutorService tasks) throws Exception {
        phase = new Phase("steady");
        for (int second = 2; second <= WINDOW_SECONDS; second += 2) {
            NANOSECONDS.sleep(phase.start + SECONDS.toNanos(second) - System.nanoTime());
            healthy();
            if (!after) poll(api, tasks, 0);
        }
        phase.finish();
        assertThat(phase.check.sum()).isZero();
        assertThat(phase.get.size()).isEqualTo(after ? 0 : PEOPLE * WINDOW_SECONDS / 2);
        assertThat(phase.liveViewers).hasSize(after ? PEOPLE : 0);
        if (after) assertThat(phase.signalGap).allMatch(gap -> gap < SECONDS.toNanos(15));
    }

    private void withdraw(FixtureApi api, ExecutorService tasks, long committed) throws Exception {
        if (after) {
            var pending = new ArrayList<Future<Void>>();
            long deadline = committed + SECONDS.toNanos(15);
            for (int i = 0; i < ROOM_SIZE; i++) {
                var notice = changed.poll(deadline - System.nanoTime(), NANOSECONDS);
                healthy();
                assertThat(notice).as("missing consent notice").isNotNull();
                phase.notice.add(notice.readAt - committed);
                pending.add(tasks.submit(() -> get(api, notice.slot, committed)));
            }
            for (var job : pending) job.get(15, SECONDS);
            // Give delayed cross-room deliveries a chance to fail the test.
            Thread.sleep(1100);
        } else {
            Thread.sleep(2000);
            poll(api, tasks, committed);
        }
        phase.finish();
        assertThat(phase.check.sum()).isEqualTo(after ? ROOM_SIZE : 0);
        assertThat(phase.get.size()).isEqualTo(after ? ROOM_SIZE : PEOPLE);
        assertThat(phase.fresh).hasSize(ROOM_SIZE);
        assertThat(phase.epochs).hasSize(1);
    }

    private void poll(FixtureApi api, ExecutorService tasks, long committed) throws Exception {
        var pending = new ArrayList<Future<Void>>();
        for (int i = 0; i < PEOPLE; i++) {
            int slot = i;
            pending.add(tasks.submit(() -> get(api, slot, committed)));
        }
        for (var job : pending) job.get(15, SECONDS);
    }

    private Void get(FixtureApi api, int slot, long committed) throws Exception {
        String path = rooms.get(slot / ROOM_SIZE) + "/recording-consent/me";
        var request = viewers.get(slot).authenticated(path).build();
        long start = System.nanoTime();
        var result = api.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
        long end = System.nanoTime();
        assertThat(result.statusCode()).isEqualTo(200);
        phase.get.add(end - start);
        phase.body.add(result.body().length);
        fields(result, phase.fields);
        var answer = json.readTree(result.body());
        boolean affected = committed != 0 && slot < ROOM_SIZE;
        assertThat(answer.path("ready").isBoolean()).isTrue();
        assertThat(answer.path("allowed").isBoolean()).isTrue();
        assertThat(answer.path("ready").asBoolean()).isEqualTo(!affected);
        assertThat(answer.path("allowed").asBoolean()).isEqualTo(!affected || slot != 0);
        assertThat(answer.path("policyVersion").asString()).isEqualTo("meeting-audio-v1");
        String epoch = answer.path("epoch").asString("");
        assertThat(epoch.isBlank()).isFalse();
        if (epochs[slot] == null) epochs[slot] = epoch;
        assertThat(epoch.equals(epochs[slot])).isEqualTo(!affected);
        if (affected) {
            phase.epochs.add(epoch);
            phase.fresh.add(end - committed);
            phase.affectedGet.add(end - start);
        }
        return null;
    }

    private void listen(FixtureApi api, int slot, CountDownLatch initial) throws Exception {
        var request = viewers.get(slot).authenticated(rooms.get(slot / ROOM_SIZE) + "/events?consent=1")
                .header("Accept", "text/event-stream").timeout(Duration.ofSeconds(100)).build();
        long start = System.nanoTime();
        var result = api.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        try (var stream = new BufferedInputStream(result.body())) {
            connections.add(result.body());
            assertThat(result.statusCode()).isEqualTo(200);
            assertThat(result.headers().firstValue("Content-Type").orElse("")).startsWith("text/event-stream");
            fields(result, phase.streamFields);
            boolean ready = false, checked = false;
            long lastSignal = 0;
            var frame = new StringBuilder();
            while (!stopping) {
                int b = stream.read();
                if (b < 0) throw new IOException("early EOF");
                if (b > 127 || frame.length() >= 128) throw new IOException("unexpected SSE payload");
                frame.append((char) b);
                if (b != '\n') continue;
                String text = frame.toString().replace("\r\n", "\n");
                if (!text.endsWith("\n\n")) continue;
                var current = phase;
                current.streamBody.add(frame.length());
                frame.setLength(0);
                switch (text) {
                    case "event:ready\ndata:connected\n\n" -> {
                        assertThat(ready).isFalse();
                        ready = true;
                        current.ready.increment();
                        current.open.add(System.nanoTime() - start);
                        if (!after) initial.countDown();
                    }
                    case ":heartbeat\n\n" -> current.heartbeat.increment();
                    case "event:consent\ndata:alive\n\n" -> {
                        assertThat(after && ready && checked).isTrue();
                        long now = System.nanoTime();
                        current.signalGap.add(now - lastSignal);
                        lastSignal = now;
                        current.liveViewers.add(slot);
                        current.alive.increment();
                    }
                    case "event:consent\ndata:check\n\n" -> {
                        assertThat(after && ready).isTrue();
                        lastSignal = System.nanoTime();
                        current.check.increment();
                        if (!checked) {
                            checked = true;
                            initial.countDown();
                        } else {
                            assertThat(current.name).isEqualTo("withdraw");
                            assertThat(slot < ROOM_SIZE && current.notified.add(slot)).isTrue();
                            changed.add(new Notice(slot, lastSignal));
                        }
                    }
                    default -> throw new IOException("SSE frame outside public allowlist");
                }
            }
        }
    }

    private void healthy() {
        if (!failures.isEmpty()) throw new AssertionError("SSE failures: " + failures.size(), failures.peek());
    }

    private static void fields(HttpResponse<?> result, LongAdder counter) {
        result.headers().map().forEach((k,v) -> v.forEach(s -> counter.add(k.length() + s.length() + 4)));
    }

    private final class Phase {
        final String name;
        long commitUs;
        final long start = System.nanoTime(), sent = CountingSockets.sent.sum(), received = CountingSockets.received.sum();
        final LongAdder body = new LongAdder(), fields = new LongAdder(), streamFields = new LongAdder(),
                streamBody = new LongAdder(), ready = new LongAdder(), check = new LongAdder(),
                heartbeat = new LongAdder(), alive = new LongAdder();
        final Set<Integer> liveViewers = ConcurrentHashMap.newKeySet(), notified = ConcurrentHashMap.newKeySet();
        final Set<String> epochs = ConcurrentHashMap.newKeySet();
        final Queue<Long> get = new ConcurrentLinkedQueue<>(), open = new ConcurrentLinkedQueue<>(),
                notice = new ConcurrentLinkedQueue<>(), affectedGet = new ConcurrentLinkedQueue<>(),
                fresh = new ConcurrentLinkedQueue<>(), signalGap = new ConcurrentLinkedQueue<>();

        Phase(String name) { this.name = name; }

        void finish() throws Exception {
            var data = new LinkedHashMap<String,Object>();
            data.put("variant", after ? "after" : "before");
            data.put("phase", name);
            data.put("durationUs", (System.nanoTime() - start) / 1000);
            if (name.equals("steady")) data.put("windowSeconds", WINDOW_SECONDS);
            if (name.equals("withdraw")) data.put("commitUs", commitUs);
            data.put("toDb", CountingSockets.sent.sum() - sent);
            data.put("fromDb", CountingSockets.received.sum() - received);
            data.put("users", PEOPLE); data.put("rooms", rooms.size());
            data.put("getBody", body.sum()); data.put("getFields", fields.sum());
            data.put("sseBody", streamBody.sum()); data.put("sseFields", streamFields.sum());
            data.put("ready", ready.sum()); data.put("check", check.sum());
            data.put("heartbeat", heartbeat.sum()); data.put("alive", alive.sum());
            data.put("aliveViewers", liveViewers.size()); data.put("errors", failures.size());
            data.put("get", times(get)); data.put("open", times(open));
            data.put("notice", times(notice)); data.put("affectedGet", times(affectedGet));
            data.put("fresh", times(fresh));
            data.put("signalGap", times(signalGap));
            System.out.println("SSE " + json.writeValueAsString(data));
            healthy();
        }

        private static Map<String,Long> times(Queue<Long> sample) {
            var ordered = sample.stream().sorted().toList();
            int n = ordered.size();
            if (n == 0) return Map.of("count", 0L);
            return Map.of("count", (long) n, "p50us", ordered.get((n-1)/2)/1000,
                    "p95us", ordered.get((95*n+99)/100-1)/1000, "maxUs", ordered.getLast()/1000);
        }
    }
}
