package com.oneul.shareroom.incident;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.dao.DataAccessResourceFailureException;

import static com.oneul.shareroom.incident.IncidentData.Environment.LOCAL;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class MeetingFailureQueueTest {
    @Test
    void localReceiptLossIsCountedWithoutOpeningADatabaseConnection(@TempDir Path folder) throws Exception {
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var db = mock(IncidentStore.class);
        Path invalid = java.nio.file.Files.createFile(folder.resolve("file-not-directory"));
        var queue = new MeetingFailureQueue(db, Clock.systemUTC(), LOCAL, invalid.toString(), metrics);
        try {
            assertThat(queue.record(UUID.randomUUID(), UUID.randomUUID())).isFalse();
            assertThat(metrics.counter("shareroom.incident.spool.failures").count()).isOne();
            verifyNoInteractions(db);
        } finally {
            queue.stop();
            metrics.close();
        }
    }

    @Test
    void databaseOutageKeepsReceiptForANewConsumer(@TempDir Path folder) throws Exception {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        UUID request = UUID.randomUUID(), owner = UUID.randomUUID();
        var db = mock(IncidentStore.class);
        var args = folder.toString();
        var metrics = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        var queue = new MeetingFailureQueue(db, clock, LOCAL, args, metrics);
        assertThat(queue.record(request, owner)).isTrue();
        verifyNoInteractions(db);
        doThrow(new DataAccessResourceFailureException("offline")).doNothing().when(db)
                .recordMeetingFailure(LOCAL, request, owner, now);
        queue.drain();
        queue.stop();
        assertThat(metrics.counter("shareroom.incident.relay.retries").count()).isOne();
        var restarted = new MeetingFailureQueue(db, Clock.offset(clock, java.time.Duration.ofSeconds(12)), LOCAL, args, metrics);
        restarted.drain();
        restarted.drain();
        restarted.stop();
        verify(db, times(2)).recordMeetingFailure(LOCAL, request, owner, now);
        var delay = metrics.timer("shareroom.incident.relay.delay");
        assertThat(delay.count()).isOne();
        assertThat(delay.totalTime(java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(12);
        try (var files = java.nio.file.Files.list(folder.resolve("LOCAL"))) {
            assertThat(files.count()).isZero();
        }
        metrics.close();
    }
}
