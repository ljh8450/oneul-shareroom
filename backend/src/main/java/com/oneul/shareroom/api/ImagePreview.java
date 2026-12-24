package com.oneul.shareroom.api;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.Semaphore;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** A best-effort preview after authorization, outside the database transaction. */
final class ImagePreview {
    private static final Semaphore DECODER = new Semaphore(1);
    private static final int MAX_EDGE = 960;
    private static final long MAX_PIXELS = 13_000_000;

    private ImagePreview() {}

    static byte[] compress(String type, byte[] source) {
        boolean png = "image/png".equals(type);
        if (source.length < 64 * 1024 || source.length > 10 * 1024 * 1024
                || (!png && !"image/jpeg".equals(type)) || !DECODER.tryAcquire()) return null;
        try {
            if (!(png ? simplePng(source) : simpleJpeg(source))) return null;
            String format = png ? "png" : "jpeg";
            var reader = ImageIO.getImageReadersByFormatName(format).next();
            try (var input = new MemoryCacheImageInputStream(new ByteArrayInputStream(source))) {
                reader.setInput(input, true, true);
                int width = reader.getWidth(0), height = reader.getHeight(0);
                int edge = Math.max(width, height);
                if (width < 1 || height < 1 || edge > 8192 || edge <= MAX_EDGE
                        || (long) width * height > MAX_PIXELS) return null;
                var params = reader.getDefaultReadParam();
                int step = (edge + MAX_EDGE - 1) / MAX_EDGE;
                params.setSourceSubsampling(step, step, 0, 0);
                var image = reader.read(0, params);
                var bytes = new ByteArrayOutputStream();
                try (var output = new MemoryCacheImageOutputStream(bytes)) {
                    if (!ImageIO.write(image, format, output)) return null;
                }
                return bytes.size() < source.length ? bytes.toByteArray() : null;
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException invalid) {
            return null;
        } finally {
            DECODER.release();
        }
    }

    // Do not expand embedded profiles, text or animation metadata. Preserve transparency.
    private static boolean simplePng(byte[] source) {
        var bytes = ByteBuffer.wrap(source);
        if (bytes.getLong(0) != 0x89504e470d0a1a0aL || bytes.getInt(8) != 13 || bytes.get(24) != 8) return false;
        int pos = 8;
        for (int count = 0; count < 4096 && pos <= source.length - 12; count++) {
            int size = bytes.getInt(pos);
            if (size < 0 || size > source.length - pos - 12) return false;
            switch (bytes.getInt(pos + 4)) {
                case 0x49484452 -> { if (pos != 8) return false; } // IHDR
                case 0x49444154 -> { } // IDAT
                case 0x49454e44 -> { return size == 0 && pos == source.length - 12; } // IEND
                case 0x504c5445, 0x74524e53, 0x70485973, 0x73524742, 0x67414d41, 0x6348524d -> {
                    if (size > 768) return false; // palette, transparency, density and colour hints
                }
                default -> { return false; }
            }
            pos += size + 12;
        }
        return false;
    }

    // Only baseline JPEG. Avoid changing the orientation of photos carrying Exif data.
    private static boolean simpleJpeg(byte[] source) {
        if ((source[0] & 255) != 255 || (source[1] & 255) != 216) return false;
        boolean baseline = false;
        for (int pos = 2, count = 0; count < 256 && pos <= source.length - 4; count++) {
            if ((source[pos] & 255) != 255) return false;
            int size = ((source[pos + 2] & 255) << 8) + (source[pos + 3] & 255);
            if (size < 2 || size > source.length - pos - 2) return false;
            switch (source[pos + 1] & 255) {
                case 0xc0 -> { if (baseline) return false; baseline = true; }
                case 0xda -> { return baseline; }
                case 0xe0, 0xdb, 0xc4, 0xdd -> { } // JFIF, quantization, Huffman and restart tables
                default -> { return false; }
            }
            pos += size + 2;
        }
        return false;
    }
}
