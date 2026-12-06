package com.oneul.shareroom.incident;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import tools.jackson.databind.ObjectMapper;

import static com.oneul.shareroom.incident.IncidentData.Environment;
import static com.oneul.shareroom.incident.IncidentData.Observation;

final class HealthMonitor implements AutoCloseable {
    private final Path file;
    private final ObjectMapper json;
    private final Clock clock;
    private final Environment environment;
    private final int failedSamples;
    private final int recoveredSamples;
    private final FileChannel lockFile;
    private final FileLock lock;
    private Snapshot state;

    HealthMonitor(Path file, ObjectMapper json, Clock clock, Environment environment, int failedSamples, int recoveredSamples)
            throws IOException {
        if (failedSamples < 1 || recoveredSamples < 1) throw new IllegalArgumentException("Invalid health thresholds");
        this.file = file.toAbsolutePath().normalize();
        this.json = json;
        this.clock = clock;
        this.environment = environment;
        this.failedSamples = failedSamples;
        this.recoveredSamples = recoveredSamples;
        Files.createDirectories(this.file.getParent());
        this.lockFile = FileChannel.open(this.file.resolveSibling(this.file.getFileName() + ".lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            this.lock = lockFile.tryLock();
            if (lock == null) throw new IOException("Health monitor state already in use");
            this.state = Files.exists(this.file) ? json.readValue(Files.readAllBytes(this.file), Snapshot.class)
                    : new Snapshot(environment, 0, 0, null, List.of());
            if (state.environment() != environment) throw new IOException("Health monitor state belongs to another environment");
        } catch (IOException | RuntimeException failure) {
            lockFile.close();
            throw failure;
        }
    }

    static boolean healthy(URI healthUrl, HttpClient client, ObjectMapper json) throws InterruptedException {
        try {
            var request = HttpRequest.newBuilder(healthUrl).timeout(Duration.ofSeconds(8))
                    .header("Accept", "application/json").GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200 && json.readTree(response.body()).path("status").asString("").equals("UP");
        } catch (IOException | RuntimeException failure) {
            return false;
        }
    }

    void sample(boolean healthy) throws IOException {
        if (state.outage() == null) {
            int count = healthy ? 0 : state.failures() + 1;
            if (count < failedSamples) save(new Snapshot(environment, count, 0, null, state.pending()));
            else transition(UUID.randomUUID(), false);
        } else {
            int count = healthy ? state.successes() + 1 : 0;
            if (count < recoveredSamples) save(new Snapshot(environment, 0, count, state.outage(), state.pending()));
            else transition(state.outage(), true);
        }
    }

    private void transition(UUID episode, boolean recovered) throws IOException {
        var pending = new ArrayList<>(state.pending());
        pending.add(new Observation(episode, clock.instant(), recovered));
        save(new Snapshot(environment, 0, 0, recovered ? null : episode, List.copyOf(pending)));
    }

    void deliverPending(IncidentStore store) throws IOException {
        while (!state.pending().isEmpty()) {
            store.observe(environment, state.pending().getFirst());
            save(new Snapshot(environment, state.failures(), state.successes(), state.outage(),
                    List.copyOf(state.pending().subList(1, state.pending().size()))));
        }
    }

    private void save(Snapshot next) throws IOException {
        if (state.equals(next)) return;
        Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(temporary, json.writeValueAsBytes(next));
        Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        state = next;
    }

    @Override
    public void close() throws IOException {
        try {
            lock.close();
        } finally {
            lockFile.close();
        }
    }

    record Snapshot(Environment environment, int failures, int successes, UUID outage, List<Observation> pending) {}
}
