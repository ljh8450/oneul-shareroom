package com.oneul.shareroom.api;

import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.LongSupplier;

import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Short-lived immutable bytes only. Every response still needs its own authorized database read. */
@Component
public class FileBodyCache {
    public enum Source { FRIEND, TEAM, MEETING, ASSET }
    private record Key(Source source, UUID resource) {}
    private record Body(UUID version, byte[] original, byte[] preview, long loaded) {
        int size() { return original.length + (preview == null ? 0 : preview.length); }
    }

    private static final long TTL = TimeUnit.MINUTES.toNanos(2);
    private final LinkedHashMap<Key, Body> bodies = new LinkedHashMap<>(32, .75f, true);
    private final ReentrantLock[] stripes = new ReentrantLock[32];
    private final LongSupplier nanos;
    private final int limit;

    public FileBodyCache() {
        this(System::nanoTime, 10 * 1024 * 1024);
    }

    FileBodyCache(LongSupplier nanos, int limit) {
        this.nanos = nanos;
        this.limit = limit;
        for (int i = 0; i < stripes.length; i++) stripes[i] = new ReentrantLock();
    }

    public ResponseEntity<byte[]> read(Source source, UUID resource, UUID actor, boolean preview, String previous,
            Function<UUID, FileDelivery.Content> readAuthorized) {
        var key = new Key(source, resource);
        var stripe = stripes[Math.floorMod(key.hashCode(), stripes.length)];
        return FileDelivery.read(actor, preview, previous, validator -> {
            // Browser revalidation can skip the body even if the process cache is empty.
            if (validator != null) return readAuthorized.apply(validator);
            var body = lookup(key);
            if (body == null) {
                // Coalesce cold reads before opening a transaction. No global lock during I/O.
                stripe.lock();
                try {
                    body = lookup(key);
                    if (body == null) return remember(key, readAuthorized.apply(null));
                } finally {
                    stripe.unlock();
                }
            }
            var file = readAuthorized.apply(body.version);
            if (!file.id().equals(body.version)) return remember(key, file);
            return new FileDelivery.Content(file.id(), file.name(), file.contentType(), body.original);
        }, (type, bytes) -> reduce(key, stripe, type, bytes));
    }

    private FileDelivery.Content remember(Key key, FileDelivery.Content file) {
        store(key, new Body(file.id(), file.bytes(), null, nanos.getAsLong()));
        return file;
    }

    private byte[] reduce(Key key, ReentrantLock stripe, String type, byte[] bytes) {
        stripe.lock();
        try {
            var body = lookup(key);
            if (body == null || body.original != bytes) return ImagePreview.compress(type, bytes);
            if (body.preview != null) return body.preview;
            var preview = ImagePreview.compress(type, bytes);
            if (preview != null) store(key, new Body(body.version, bytes, preview, body.loaded));
            return preview;
        } finally {
            stripe.unlock();
        }
    }

    private synchronized Body lookup(Key key) {
        Body body = bodies.get(key);
        if (body == null || nanos.getAsLong() - body.loaded < TTL) return body;
        bodies.remove(key);
        return null;
    }

    private synchronized void store(Key key, Body body) {
        if (body.size() > limit || nanos.getAsLong() - body.loaded >= TTL) return;
        bodies.put(key, body);
        int used = bodies.values().stream().mapToInt(Body::size).sum();
        while (used > limit || bodies.size() > 32) used -= bodies.pollFirstEntry().getValue().size();
    }

    @Scheduled(fixedDelay = 30_000)
    synchronized void expire() {
        long now = nanos.getAsLong();
        bodies.values().removeIf(body -> now - body.loaded >= TTL);
    }
}
