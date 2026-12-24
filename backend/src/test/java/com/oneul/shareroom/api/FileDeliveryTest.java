package com.oneul.shareroom.api;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import java.util.zip.CRC32;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FileDeliveryTest {
    private final UUID viewer = UUID.randomUUID();
    private final UUID version = UUID.randomUUID();

    @Test
    void previewsOnlyWhenSmallerAndRevalidatesWithoutAnotherPayload() throws Exception {
        var image = new BufferedImage(1920, 1080, BufferedImage.TYPE_INT_RGB);
        var noise = new Random(278);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                int base = ((x / 8) << 16) | ((y / 5) << 8) | ((x + y) / 14);
                image.setRGB(x, y, base ^ (noise.nextInt() & 0x1f1f1f));
            }
        }
        for (var format : List.of("jpeg", "png")) {
            var buffer = new ByteArrayOutputStream();
            ImageIO.write(image, format, buffer);
            var bytes = buffer.toByteArray();
            var original = new FileDelivery.Content(version, "sample." + format, "image/" + format, bytes);
            var full = FileDelivery.read(viewer, false, null, id -> original);
            assertThat(full.getBody()).isEqualTo(bytes);
            assertThat(full.getHeaders().getContentDisposition().getFilename()).isEqualTo(original.name());
            for (int attempt = 1; attempt <= 3; attempt++) {
                var preview = FileDelivery.read(viewer, true, full.getHeaders().getETag(), id -> {
                    assertThat(id).isNull();
                    return original;
                });
                var shrunk = preview.getBody();
                assertThat(shrunk.length).isLessThan(bytes.length);
                assertThat(preview.getHeaders().getContentType().toString()).isEqualTo(original.contentType());
                var decoded = ImageIO.read(new ByteArrayInputStream(shrunk));
                assertThat(decoded.getWidth()).isEqualTo(960);
                assertThat(decoded.getHeight()).isEqualTo(540);
                String etag = preview.getHeaders().getETag();
                var hit = FileDelivery.read(viewer, true, etag, id -> {
                    assertThat(id).isEqualTo(version);
                    return new FileDelivery.Content(id, original.name(), original.contentType(), null);
                });
                assertThat(hit.getStatusCode().value()).isEqualTo(304);
                assertThat(hit.getBody()).isNull();
                assertThat(hit.getHeaders().getCacheControl()).isEqualTo("private, no-store");
                assertThat(hit.getHeaders().getETag()).isEqualTo(etag);
                System.out.printf("FILE_DELIVERY format=%s attempt=%d original=%d preview=%d hit=%d hit_body=0%n",
                        format, attempt, bytes.length, shrunk.length, hit.getStatusCode().value());
            }
            if (format.equals("png")) {
                // Keep the IHDR CRC valid so the size guard sees the declared dimensions.
                for (int[] size : List.of(new int[]{5000, 3000}, new int[]{8193, 64})) {
                    var huge = bytes.clone();
                    ByteBuffer.wrap(huge).putInt(16, size[0]).putInt(20, size[1]);
                    var crc = new CRC32();
                    crc.update(huge, 12, 17);
                    ByteBuffer.wrap(huge).putInt(29, (int) crc.getValue());
                    assertThat(ImagePreview.compress("image/png", huge)).isNull();
                }
            } else {
                // APP1 may carry Exif orientation. A preview must not silently rotate it.
                var withMetadata = bytes.clone();
                withMetadata[3] = (byte) 0xe1;
                assertThat(ImagePreview.compress("image/jpeg", withMetadata)).isNull();
            }
        }
    }

    @Test
    void cachedBytesRequireCurrentPermissionActorVersionAndVariant() {
        var source = new FileDelivery.Content(version, "memo.txt", "text/plain", new byte[]{1, 2, 3});
        var tag = FileDelivery.read(viewer, false, null, id -> source).getHeaders().getETag();
        assertThatThrownBy(() -> FileDelivery.read(viewer, false, tag, id -> {
            throw new ApiFailure(ApiFailure.Reason.NOT_FOUND);
        })).isInstanceOf(ApiFailure.class);
        var other = FileDelivery.read(UUID.randomUUID(), false, tag, id -> {
            assertThat(id).isNull();
            return source;
        });
        assertThat(other.getHeaders().getETag()).isNotEqualTo(tag);
        assertThat(other.getStatusCode().value()).isEqualTo(200);
        var changed = FileDelivery.read(viewer, false, tag, id ->
                new FileDelivery.Content(UUID.randomUUID(), source.name(), source.contentType(), new byte[]{4}));
        assertThat(changed.getStatusCode().value()).isEqualTo(200);
        assertThat(changed.getBody()).containsExactly(4);
        var missed = FileDelivery.read(viewer, true, tag, id -> source);
        assertThat(missed.getBody()).isEqualTo(source.bytes());
        assertThat(missed.getHeaders().getETag()).isNotEqualTo(tag);
        assertThat(FileDelivery.read(viewer, false, "invalid", id -> source).getStatusCode().value()).isEqualTo(200);
    }

    @Test
    void malformedOversizeAndUnsupportedImagesUseTheOriginal() {
        byte[] malformed = new byte[65536];
        assertThat(ImagePreview.compress("image/png", malformed)).isNull();
        assertThat(ImagePreview.compress("image/webp", malformed)).isNull();
        malformed[0] = (byte) 255;
        malformed[1] = (byte) 216;
        assertThat(ImagePreview.compress("image/jpeg", malformed)).isNull();
        assertThat(ImagePreview.compress("image/jpeg", new byte[10 * 1024 * 1024 + 1])).isNull();
    }
}
