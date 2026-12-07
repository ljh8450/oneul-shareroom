package com.oneul.shareroom.account;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.nio.file.*;
import java.sql.Connection;
import java.util.*;
import java.util.concurrent.*;

import java.util.zip.*;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

@EnabledIfEnvironmentVariable(named="SHAREROOM_EXPORT_COMPARISON", matches="1")
class ArchiveIoComparisonTest {
    enum Mode { STREAM, SYNC_FILE, ASYNC_FILE, RAW_COPY }
    record Result(long held, long first, long end, long temp, long receiverBytes, long checksum) {}

    @Test
    void compareSlowReceivers(@TempDir Path scratch) throws Exception {
        try (var pg = new PostgreSQLContainer("postgres:17.12")) {
            pg.start();
            var cfg = new HikariConfig();
            cfg.setJdbcUrl(pg.getJdbcUrl()); cfg.setUsername(pg.getUsername()); cfg.setPassword(pg.getPassword());
            cfg.setMaximumPoolSize(4);
            try (var db = new HikariDataSource(cfg); var tasks = Executors.newFixedThreadPool(4)) {
                try (var c = db.getConnection(); var s = c.createStatement()) {
                    s.execute("CREATE TABLE chunks(i int primary key, body bytea not null)");
                    var random = new Random(70);
                    try (var insert = c.prepareStatement("INSERT INTO chunks VALUES(?,?)")) {
                        for (int i=0; i<32; i++) {
                            byte[] chunk = new byte[8192]; random.nextBytes(chunk);
                            insert.setInt(1,i); insert.setBytes(2,chunk); insert.executeUpdate();
                        }
                    }
                }
                Long expectedChecksum = null;
                for (Mode mode : Mode.values()) {
                    List<Long> held = new ArrayList<>(), first = new ArrayList<>(), end = new ArrayList<>(), reads = new ArrayList<>();
                    long storage = 0, peakHeapDelta = 0, bytes = 0;
                    for (int round = 0; round <= 5; round++) {
                        long initialHeap = heap();
                        var ready = new CountDownLatch(4);
                        var go = new CountDownLatch(1);
                        var finished = new CountDownLatch(4);
                        var futures = new ArrayList<Future<Result>>();
                        for (int i=0; i<4; i++) futures.add(tasks.submit(() -> {
                            try { return export(db, mode, scratch, ready, go); }
                            finally { finished.countDown(); }
                        }));
                        try { assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue(); }
                        finally { go.countDown(); }
                        do {
                            long start = System.nanoTime();
                            try (var c = db.getConnection(); var s = c.createStatement(); var r = s.executeQuery("SELECT i FROM chunks WHERE i=1")) {
                                assertThat(r.next()).isTrue();
                            }
                            if (round>0) {
                                reads.add(System.nanoTime()-start);
                                peakHeapDelta=Math.max(peakHeapDelta,heap()-initialHeap);
                            }
                        } while (!finished.await(3,TimeUnit.MILLISECONDS));
                        for (var f : futures) {
                            var result=f.get(5,TimeUnit.SECONDS);
                            if (expectedChecksum == null) expectedChecksum = result.checksum();
                            assertThat(result.checksum()).isEqualTo(expectedChecksum.longValue());
                            if (round>0) {
                                held.add(result.held); first.add(result.first); end.add(result.end);
                                storage=Math.max(storage,result.temp); bytes=result.receiverBytes;
                            }
                        }
                    }
                    System.out.printf(Locale.ROOT,"EXPORT mode=%s db_hold_p95_ms=%.3f read_p95_ms=%.3f read_max_ms=%.3f "
                                    + "first_p95_ms=%.3f finish_p95_ms=%.3f max_temp_per_export=%d sampled_heap_delta=%d zip_bytes=%d%n",
                            mode,p95(held),p95(reads),Collections.max(reads)/1e6,p95(first),p95(end),storage,peakHeapDelta,bytes);
                }
            }
        }
    }

    private Result export(HikariDataSource db, Mode mode, Path scratch, CountDownLatch ready, CountDownLatch go) throws Exception {
        var file = mode==Mode.STREAM ? null : Files.createTempFile(scratch,"fixture-",".bin");
        var sink = new Receiver();
        long started=System.nanoTime(), held, size=0;
        try {
            try (var c=db.getConnection()) {
                c.setAutoCommit(false);
                c.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
                long acquired=System.nanoTime();
                ready.countDown();
                if (!go.await(5,TimeUnit.SECONDS)) throw new IllegalStateException("load start");
                if (mode == Mode.STREAM) {
                    try (var zip = zip(sink)) { read(c,zip); }
                } else {
                    try (var output = Files.newOutputStream(file)) {
                        if (mode==Mode.RAW_COPY) read(c,output);
                        else try (var zip=zip(output)) { read(c,zip); }
                    }
                }
                c.commit();
                held=System.nanoTime()-acquired;
            }
            if (file != null) {
                size=Files.size(file);
                // The async client polls a ready file on a fixed 50 ms interval.
                if (mode==Mode.ASYNC_FILE) {
                    long period=TimeUnit.MILLISECONDS.toNanos(50), elapsed=System.nanoTime()-started;
                    TimeUnit.NANOSECONDS.sleep(period - elapsed%period);
                }
                if (mode==Mode.RAW_COPY) {
                    try (var zip=zip(sink)) { Files.copy(file,zip); }
                } else Files.copy(file,sink);
            }
            return new Result(held,sink.first-started,System.nanoTime()-started,size,sink.bytes,sink.checksum.getValue());
        } finally {
            if(file!=null) Files.deleteIfExists(file);
        }
    }

    private static ZipOutputStream zip(OutputStream output) throws IOException {
        var zip=new ZipOutputStream(new BufferedOutputStream(output,8192));
        var entry=new ZipEntry("fixture.bin");
        entry.setTime(1704067200000L); zip.putNextEntry(entry);
        return zip;
    }
    private static void read(Connection c, OutputStream out) throws Exception {
        try (var s=c.prepareStatement("SELECT body FROM chunks ORDER BY i")) {
            s.setFetchSize(1);
            try (var r=s.executeQuery()) {
                while(r.next()) try(var chunk=r.getBinaryStream(1)) { chunk.transferTo(out); }
            }
        }
    }
    private static class Receiver extends OutputStream {
        long bytes, first;
        final CRC32 checksum = new CRC32();
        public void write(int b) throws IOException { write(new byte[]{(byte)b},0,1); }
        public void write(byte[] b,int off,int len) throws IOException {
            if (bytes==0) first=System.nanoTime();
            bytes+=len;
            checksum.update(b,off,len);
            try { TimeUnit.NANOSECONDS.sleep((long)len*1_000_000_000L/(2*1024*1024)); }
            catch(InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
        }
    }
    private static long heap() { return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed(); }
    private static double p95(List<Long> n) { Collections.sort(n); return n.get((int)Math.ceil(n.size()*.95)-1)/1e6; }
}
