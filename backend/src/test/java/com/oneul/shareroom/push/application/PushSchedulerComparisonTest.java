package com.oneul.shareroom.push.application;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import com.oneul.shareroom.push.infrastructure.WebPushSender;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** Synthetic provider, real dispatch threads and local PostgreSQL. No push credentials or network calls. */
@EnabledIfEnvironmentVariable(named="SHAREROOM_PUSH_COMPARISON", matches="1")
class PushSchedulerComparisonTest {
    @Test
    void compareASingleScheduledThreadWithAnIndependentPushLane() throws Exception {
        try (var pg = new PostgreSQLContainer("postgres:17.12")) {
            pg.start();
            var config = new HikariConfig();
            config.setJdbcUrl(pg.getJdbcUrl());
            config.setUsername(pg.getUsername());
            config.setPassword(pg.getPassword());
            config.setMaximumPoolSize(4);
            try (var db = new HikariDataSource(config)) {
                try (var c = db.getConnection(); var s = c.createStatement()) {
                    s.execute("CREATE TABLE app_writes (n integer NOT NULL)");
                    s.executeUpdate("INSERT INTO app_writes VALUES(0)");
                }
                for (boolean isolate : List.of(false, true)) compare(db, isolate);
                try (var c = db.getConnection(); var s = c.createStatement();
                     var rows = s.executeQuery("SELECT n FROM app_writes")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(2 * 6 * 20);
                }
            }
        }
    }

    private void compare(HikariDataSource db, boolean isolate) throws Exception {
        var poll = new ArrayList<Long>();
        var wait = new ArrayList<Long>();
        var save = new ArrayList<Long>();
        var delivery = new ArrayList<Long>();
        try (var timer = Executors.newSingleThreadScheduledExecutor()) {
            for (int round=0; round<=5; round++) {
                var start = new CountDownLatch(1);
                var end = new CountDownLatch(1);
                var receipts = new ArrayList<Long>();
                var metrics = new SimpleMeterRegistry();
                var batch = new PersonalPushWorker(null,null) {
                    @Override public void runBatch(BooleanSupplier running, Consumer<WebPushSender.Result> observe)
                            throws InterruptedException {
                        long begin = System.nanoTime();
                        start.countDown();
                        for (int i=0; i<20; i++) {
                            Thread.sleep(i%3 == 0 ? 120 : 2);
                            var outcome = i%3 == 2 ? WebPushSender.Outcome.REJECTED : WebPushSender.Outcome.ACCEPTED;
                            observe.accept(new WebPushSender.Result(outcome, null, null));
                            receipts.add(System.nanoTime() - begin);
                        }
                        end.countDown();
                    }
                };
                var dispatch = new PushDispatcher(null,batch,null,null,Clock.systemUTC(),metrics);
                try {
                    var task = timer.submit((Runnable) () -> {
                        if (isolate) dispatch.personal();
                        else batch.poll();
                    });
                    assertThat(start.await(5,TimeUnit.SECONDS)).isTrue();
                    long submitted = System.nanoTime();
                    // A routine or stats tick becomes eligible while the first provider is still busy.
                    var next = timer.submit(() -> System.nanoTime() - submitted);
                    for (int i=0; i<20; i++) {
                        long begin = System.nanoTime();
                        try (var c = db.getConnection()) {
                            if (round>0) wait.add(System.nanoTime() - begin);
                            try (var s = c.createStatement()) {
                                assertThat(s.executeUpdate("UPDATE app_writes SET n=n+1")).isOne();
                            }
                        }
                        if (round>0) save.add(System.nanoTime() - begin);
                    }
                    task.get(5,TimeUnit.SECONDS);
                    long latency = next.get(5,TimeUnit.SECONDS);
                    assertThat(end.await(5,TimeUnit.SECONDS)).isTrue();
                    assertThat(receipts).hasSize(20);
                    if (round>0) {
                        poll.add(latency);
                        delivery.addAll(receipts);
                    }
                } finally {
                    dispatch.stop();
                    metrics.close();
                }
            }
        }
        System.out.printf(Locale.ROOT, "DISPATCH isolated=%s rounds=5 writes=100 receipts=100 tick_median_ms=%.3f "
                        + "delivery_p95_ms=%.3f pool_wait_p95_ms=%.6f write_p95_ms=%.3f%n",
                isolate, quantile(poll,.5), quantile(delivery,.95), quantile(wait,.95), quantile(save,.95));
    }

    private static double quantile(List<Long> values, double ratio) {
        Collections.sort(values);
        return values.get((int)Math.ceil(values.size()*ratio)-1)/1e6;
    }
}
