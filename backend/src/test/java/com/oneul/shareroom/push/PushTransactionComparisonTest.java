package com.oneul.shareroom.push;


import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named = "SHAREROOM_PUSH_COMPARISON", matches = "1")
class PushTransactionComparisonTest {
    enum Mode { LEGACY, SHORT_CLAIM, OUTBOX, RESERVED_POOL }

    @Test
    void compareConnectionAndAccountContention() throws Exception {
        try (var pg = new PostgreSQLContainer("postgres:17.12")) {
            pg.start();
            try (var db = pool(pg, 1); var c = db.getConnection(); var s = c.createStatement()) {
                s.execute("CREATE TABLE accounts(id int PRIMARY KEY, writes int NOT NULL DEFAULT 0)");
                s.execute("INSERT INTO accounts(id) VALUES(1),(2)");
                s.execute("CREATE TABLE push_intent(id int PRIMARY KEY)");
            }
            for (Mode mode : Mode.values()) {
                try (var app = pool(pg, mode == Mode.RESERVED_POOL ? 3 : 4);
                     var reserved = mode == Mode.RESERVED_POOL ? pool(pg, 1) : null) {
                    for (int delay : new int[]{2, 120}) compare(app, reserved == null ? app : reserved, mode, delay);
                }
            }
        }
    }

    private static HikariDataSource pool(PostgreSQLContainer pg, int cap) {
        var config = new HikariConfig();
        config.setJdbcUrl(pg.getJdbcUrl());
        config.setUsername(pg.getUsername());
        config.setPassword(pg.getPassword());
        config.setMaximumPoolSize(cap);
        config.setMinimumIdle(cap);
        return new HikariDataSource(config);
    }

    record Work(long acquisition, long duration) {}
    record Delivery(long lock, long connection, long total, int activeDuringProvider) {}

    private void compare(HikariDataSource app, HikariDataSource workers, Mode mode, int delay) throws Exception {
        List<Long> acquisition = new ArrayList<>(), same = new ArrayList<>(), other = new ArrayList<>(),
                lock = new ArrayList<>(), connection = new ArrayList<>(), total = new ArrayList<>();
        int active = 0;
        try (var tasks = Executors.newFixedThreadPool(5)) {
            for (int round = 0; round <= 20; round++) {
                var ready = new CountDownLatch(1);
                var go = new CountDownLatch(1);
                var pushed = tasks.submit(() -> dispatch(workers, mode, delay, ready, go));
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                var requests = new ArrayList<java.util.concurrent.Future<Work>>();
                for (int i = 0; i < 4; i++) {
                    boolean write = i < 2;
                    requests.add(tasks.submit(() -> { go.await(); return request(app, write); }));
                }
                go.countDown();
                for (int i = 0; i < requests.size(); i++) {
                    var result = requests.get(i).get(5, TimeUnit.SECONDS);
                    if (round > 0) {
                        acquisition.add(result.acquisition());
                        (i < 2 ? same : other).add(result.duration());
                    }
                }
                var delivery = pushed.get(5, TimeUnit.SECONDS);
                if (round > 0) {
                    lock.add(delivery.lock()); connection.add(delivery.connection()); total.add(delivery.total());
                    active = Math.max(active, delivery.activeDuringProvider());
                }
            }
        }
        System.out.printf(Locale.ROOT, "PUSH mode=%s provider_ms=%d peak_worker_pool_before_clients=%d pool_wait_p95_ms=%.3f "
                        + "same_write_p95_ms=%.3f other_read_p95_ms=%.3f lock_p95_ms=%.3f worker_conn_p95_ms=%.3f "
                        + "delivery_p95_ms=%.3f%n",
                mode, delay, active, p95(acquisition), p95(same), p95(other), p95(lock), p95(connection), p95(total));
    }

    private Work request(HikariDataSource db, boolean write) throws Exception {
        long start = System.nanoTime();
        try (var c = db.getConnection(); var s = c.createStatement()) {
            long acquired = System.nanoTime() - start;
            if (write) s.executeUpdate("UPDATE accounts SET writes=writes+1 WHERE id=1");
            else try (var rows = s.executeQuery("SELECT writes FROM accounts WHERE id=2")) { assertThat(rows.next()).isTrue(); }
            return new Work(acquired, System.nanoTime() - start);
        }
    }

    private Delivery dispatch(HikariDataSource db, Mode mode, int delay, CountDownLatch ready, CountDownLatch go)
            throws Exception {
        long start = System.nanoTime(), held, lock;
        boolean inside = mode == Mode.LEGACY || mode == Mode.RESERVED_POOL;
        int active;
        try (var c = db.getConnection()) {
            long acquired = System.nanoTime();
            c.setAutoCommit(false);
            try (var s = c.createStatement()) {
                s.execute("SELECT id FROM accounts WHERE id=1 FOR NO KEY UPDATE");
                long locked = System.nanoTime();
                if (mode == Mode.OUTBOX) s.execute("INSERT INTO push_intent VALUES(1)");
                if (inside) {
                    active = db.getHikariPoolMXBean().getActiveConnections();
                    ready.countDown();
                    if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("clients unavailable");
                    Thread.sleep(delay);
                } else active = 0;
                c.commit();
                lock = System.nanoTime() - locked;
            }
            held = System.nanoTime() - acquired;
        }
        if (!inside) {
            if (mode == Mode.OUTBOX) {
                long pickup = System.nanoTime();
                try (var c = db.getConnection(); var s = c.createStatement()) { s.executeUpdate("DELETE FROM push_intent WHERE id=1"); }
                held += System.nanoTime() - pickup;
            }
            active = db.getHikariPoolMXBean().getActiveConnections();
            ready.countDown();
            if (!go.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("clients unavailable");
            Thread.sleep(delay);
        }
        return new Delivery(lock, held, System.nanoTime() - start, active);
    }

    private double p95(List<Long> sample) {
        Collections.sort(sample);
        return sample.get((int) Math.ceil(sample.size() * .95) - 1) / 1e6;
    }
}
