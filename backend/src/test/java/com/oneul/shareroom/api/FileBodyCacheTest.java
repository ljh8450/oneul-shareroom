package com.oneul.shareroom.api;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static com.oneul.shareroom.api.FileBodyCache.Source.*;
import static org.assertj.core.api.Assertions.*;

class FileBodyCacheTest {
    private final UUID actor = UUID.randomUUID();
    private final UUID message = UUID.randomUUID();
    private final UUID version = UUID.randomUUID();
    private final AtomicInteger checks = new AtomicInteger();
    private final AtomicInteger loads = new AtomicInteger();

    private static void finish(boolean commit, Runnable action) {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            action.run();
            for (var hook : TransactionSynchronizationManager.getSynchronizations()) {
                if (commit) hook.afterCommit();
                hook.afterCompletion(commit ? TransactionSynchronization.STATUS_COMMITTED
                        : TransactionSynchronization.STATUS_ROLLED_BACK);
            }
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    private void assertHint(FileBodyCache cache, FileBodyCache.Source source, UUID id, UUID expected) {
        assertThatThrownBy(() -> cache.read(source, id, actor, false, null, hint -> {
            assertThat(hint).isEqualTo(expected);
            throw new ApiFailure(ApiFailure.Reason.NOT_FOUND);
        })).isInstanceOf(ApiFailure.class);
    }

    @Test
    void onlyCommittedVerifiedBytesCanFillVacanciesAndReadsStillCheckAccess() {
        var now = new AtomicLong();
        var cache = new FileBodyCache(now::get, 4);
        byte[] upload = {97, 98};
        var checksum = HexFormat.of().formatHex(ApiRequest.sha256("ab"));
        Runnable register = () -> cache.uploaded(TEAM, message, version, version, upload, checksum);
        register.run();
        finish(false, register);
        assertHint(cache, TEAM, message, null);
        finish(true, () -> {
            register.run();
            upload[0] = 1;
        });
        assertHint(cache, TEAM, message, null);
        upload[0] = 97;
        cache.read(ASSET, actor, actor, false, null, loader(actor, new byte[2]));
        finish(true, () -> {
            register.run();
            assertHint(cache, TEAM, message, null);
        });
        finish(true, () -> cache.uploaded(FRIEND, message, version, version, upload, checksum));
        assertHint(cache, FRIEND, message, null);
        assertHint(cache, ASSET, actor, actor);
        upload[0] = 2;
        var response = cache.read(TEAM, message, actor, false, null, loader(version, new byte[]{9}));
        assertThat(response.getBody()).containsExactly(97, 98);
        assertThat(loads).hasValue(1);
        now.set(TimeUnit.MINUTES.toNanos(2));
        assertHint(cache, TEAM, message, null);
        var unavailable = new FileBodyCache(() -> { throw new IllegalStateException(); }, 4);
        finish(true, () -> unavailable.uploaded(TEAM, message, version, version, upload, checksum));
    }

    @Test
    void seedsUseOnlySpareSlotsAndCommittedRevocationClearsEveryRevisionOfOneAsset() {
        var cache = new FileBodyCache();
        var ids = java.util.stream.Stream.generate(UUID::randomUUID).limit(33).toList();
        var checksum = HexFormat.of().formatHex(ApiRequest.sha256("x"));
        finish(true, () -> {
            for (var id : ids) cache.uploaded(ASSET, id, id, id.equals(ids.get(1)) ? ids.getFirst() : id,
                    new byte[]{120}, checksum);
        });
        assertHint(cache, ASSET, ids.getLast(), null);
        finish(false, () -> cache.revoked(ids.getFirst()));
        for (int i = 0; i < 32; i++) assertHint(cache, ASSET, ids.get(i), ids.get(i));
        finish(true, () -> cache.revoked(ids.getFirst()));
        assertHint(cache, ASSET, ids.getFirst(), null);
        assertHint(cache, ASSET, ids.get(1), null);
        assertHint(cache, ASSET, ids.get(2), ids.get(2));
    }

    private Function<UUID, FileDelivery.Content> loader(UUID file, byte[] bytes) {
        return hint -> {
            checks.incrementAndGet();
            if (!file.equals(hint)) loads.incrementAndGet();
            return new FileDelivery.Content(file, "sample.jpg", "image/jpeg", file.equals(hint) ? null : bytes);
        };
    }

    @Test
    void concurrentReadersShareOnePayloadButNeverAnAuthorization() throws Exception {
        var bytes = new byte[256 * 1024];
        var reader = loader(version, bytes);
        for (int i = 0; i < 100; i++) {
            FileDelivery.read(UUID.randomUUID(), false, null, reader);
        }
        int before = loads.getAndSet(0);
        assertThat(before).isEqualTo(100);
        checks.set(0);
        var cache = new FileBodyCache();
        var start = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var tasks = new ArrayList<Future<byte[]>>();
            for (int i = 0; i < 100; i++) {
                tasks.add(pool.submit(() -> {
                    start.await();
                    return cache.read(TEAM, message, UUID.randomUUID(), false, null, reader).getBody();
                }));
            }
            start.countDown();
            for (var task : tasks) assertThat(task.get(10, TimeUnit.SECONDS)).isSameAs(bytes);
        }
        assertThat(checks).hasValue(100);
        assertThat(loads).hasValue(1);
        System.out.printf("FILE_FANOUT checks=%d loaderBytesBefore=%d loaderBytesAfter=%d%n",
                checks.get(), before * bytes.length, loads.get() * bytes.length);
    }

    @Test
    void repeatedPreviewsAndOriginalShareOneBodyAndPreview() throws Exception {
        var image = new BufferedImage(1200, 600, BufferedImage.TYPE_INT_RGB);
        var noise = new Random(278);
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) image.setRGB(x, y, noise.nextInt());
        var output = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", output);
        var bytes = output.toByteArray();
        var reader = loader(version, bytes);
        var cache = new FileBodyCache();
        var first = cache.read(FRIEND, message, actor, true, null, reader);
        assertThat(first.getBody().length).isLessThan(bytes.length);
        var next = cache.read(FRIEND, message, UUID.randomUUID(), true, first.getHeaders().getETag(), reader);
        assertThat(next.getBody()).isSameAs(first.getBody());
        var full = cache.read(FRIEND, message, actor, false, first.getHeaders().getETag(), reader);
        assertThat(full.getBody()).isSameAs(bytes);
        assertThat(cache.read(FRIEND, message, actor, false, full.getHeaders().getETag(), reader)
                .getStatusCode().value()).isEqualTo(304);
        assertThat(checks).hasValue(4);
        assertThat(loads).hasValue(1);
    }

    @Test
    void rechecksRevocationsVersionsAndDifferentResourceKinds() {
        var cache = new FileBodyCache();
        var reader = loader(version, new byte[]{1});
        var tag = cache.read(MEETING, message, actor, false, null, reader).getHeaders().getETag();
        for (String prior : new String[]{null, tag}) {
            assertThatThrownBy(() -> cache.read(MEETING, message, actor, false, prior, hint -> {
                assertThat(hint).isEqualTo(version);
                throw new ApiFailure(ApiFailure.Reason.NOT_FOUND);
            })).isInstanceOf(ApiFailure.class);
        }
        var other = cache.read(ASSET, message, actor, false, null, loader(version, new byte[]{2}));
        assertThat(other.getBody()).containsExactly(2);
        var changed = cache.read(MEETING, message, actor, false, null, loader(UUID.randomUUID(), new byte[]{3}));
        assertThat(changed.getBody()).containsExactly(3);
        assertThat(changed.getHeaders().getETag()).isNotEqualTo(tag);
    }

    @Test
    void byteBudgetEvictsTheLeastRecentlyUsedAndHitsNeverExtendExpiry() {
        var time = new AtomicLong();
        var cache = new FileBodyCache(time::get, 4);
        var reader = loader(version, new byte[2]);
        cache.read(TEAM, message, actor, false, null, reader);
        cache.read(FRIEND, message, actor, false, null, reader);
        time.set(TimeUnit.SECONDS.toNanos(119));
        cache.read(TEAM, message, actor, false, null, reader);
        cache.read(ASSET, message, actor, false, null, reader);
        cache.read(TEAM, message, actor, false, null, reader);
        assertThat(loads).hasValue(3);
        time.set(TimeUnit.MINUTES.toNanos(2));
        cache.read(TEAM, message, actor, false, null, reader);
        cache.read(ASSET, message, actor, false, null, reader);
        assertThat(loads).hasValue(4);
        cache.read(FRIEND, message, actor, false, null, reader);
        assertThat(loads).hasValue(5);
    }
}
