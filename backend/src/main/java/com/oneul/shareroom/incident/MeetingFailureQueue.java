package com.oneul.shareroom.incident;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class MeetingFailureQueue {
    private static final Logger LOG = LoggerFactory.getLogger(MeetingFailureQueue.class);
    private final Path directory;
    private final IncidentStore incidents;
    private final IncidentData.Environment environment;
    private final Clock clock;
    private final MeterRegistry metrics;
    private final Timer delay;
    private final ScheduledExecutorService consumer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("meeting-failure-relay").factory());

    MeetingFailureQueue(IncidentStore incidents, Clock clock,
            @Value("${shareroom.incident.environment:LOCAL}") IncidentData.Environment environment,
            @Value("${shareroom.incident.spool:.oneul/meeting-failures}") String root, MeterRegistry metrics) {
        this.metrics = metrics;
        this.delay = metrics.timer("shareroom.incident.relay.delay");
        this.directory = Path.of(root).resolve(environment.name());
        this.incidents = incidents;
        this.clock = clock;
        this.environment = environment;
    }

    // An empty directory entry is the entire message. A reader can never see half a payload.
    public boolean record(UUID request, UUID owner) {
        try {
            Files.createDirectories(directory);
            Files.createFile(directory.resolve(clock.instant().toEpochMilli() + "_" + owner + "_" + request + ".pending"));
            return true;
        } catch (IOException | SecurityException failure) {
            metrics.counter("shareroom.incident.spool.failures").increment();
            LOG.error("Meeting failure spool unavailable requestId={}", request);
            return false;
        }
    }

    @PostConstruct
    void start() {
        consumer.scheduleWithFixedDelay(this::drain, 1, 1, TimeUnit.SECONDS);
    }

    void drain() {
        if (!Files.isDirectory(directory)) return;
        try (var files = Files.newDirectoryStream(directory, "*.pending")) {
            int count = 0;
            for (var file : files) {
                String name = file.getFileName().toString();
                String[] parts = name.substring(0, name.length() - ".pending".length()).split("_");
                if (parts.length != 3) continue;
                try {
                    UUID request = UUID.fromString(parts[2]);
                    Instant failedAt = Instant.ofEpochMilli(Long.parseLong(parts[0]));
                    incidents.recordMeetingFailure(environment, request, UUID.fromString(parts[1]), failedAt);
                    delay.record(Duration.between(failedAt, clock.instant()));
                } catch (IllegalArgumentException malformed) {
                    LOG.warn("Invalid meeting failure spool entry");
                    continue;
                }
                Files.deleteIfExists(file);
                if (++count >= 50) break;
            }
        } catch (IOException | RuntimeException unavailable) {
            metrics.counter("shareroom.incident.relay.retries").increment();
            LOG.warn("Meeting failure relay will retry ({})", unavailable.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void stop() {
        consumer.shutdownNow();
    }
}
