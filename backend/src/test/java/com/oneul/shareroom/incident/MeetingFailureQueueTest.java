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
    void databaseOutageKeepsReceiptForANewConsumer(@TempDir Path folder) throws Exception {
        Instant now = Instant.parse("2026-01-01T00:00:00Z");
        var clock = Clock.fixed(now, ZoneOffset.UTC);
        UUID request = UUID.randomUUID(), owner = UUID.randomUUID();
        var db = mock(IncidentStore.class);
        var args = folder.toString();
        var queue = new MeetingFailureQueue(db, clock, LOCAL, args);
        assertThat(queue.record(request, owner)).isTrue();
        verifyNoInteractions(db);
        doThrow(new DataAccessResourceFailureException("offline")).doNothing().when(db)
                .recordMeetingFailure(LOCAL, request, owner, now);
        queue.drain();
        queue.stop();
        var restarted = new MeetingFailureQueue(db, clock, LOCAL, args);
        restarted.drain();
        restarted.drain();
        restarted.stop();
        verify(db, times(2)).recordMeetingFailure(LOCAL, request, owner, now);
        try (var files = java.nio.file.Files.list(folder.resolve("LOCAL"))) {
            assertThat(files.count()).isZero();
        }
    }
}
