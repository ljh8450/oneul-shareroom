package com.oneul.shareroom.api;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

/** A file version has an immutable id. The app holds a small in-memory copy, never an HTTP cache entry. */
public final class FileDelivery {
    private FileDelivery() {}

    public record Content(UUID id, String name, String contentType, byte[] bytes, UUID root) {
        public Content(UUID id, String name, String contentType, byte[] bytes) {
            this(id, name, contentType, bytes, id);
        }
    }

    public static ResponseEntity<byte[]> read(UUID actor, boolean preview, String previous,
            Function<UUID, Content> readAuthorized) {
        return read(actor, preview, previous, readAuthorized, ImagePreview::compress);
    }

    static ResponseEntity<byte[]> read(UUID actor, boolean preview, String previous,
            Function<UUID, Content> readAuthorized, BiFunction<String, byte[], byte[]> reduce) {
        // The validator can only suppress bytes. Always check the current owner/room and visibility.
        UUID cached = matchingVersion(actor, preview, previous);
        Content file = readAuthorized.apply(cached);
        boolean unchanged = file.id().equals(cached);
        var response = ResponseEntity.status(unchanged ? HttpStatus.NOT_MODIFIED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .header("X-Content-Type-Options", "nosniff")
                .eTag(tag(actor, file.id(), preview));
        if (unchanged) return response.build();
        byte[] small = preview ? reduce.apply(file.contentType(), file.bytes()) : null;
        String name = small == null ? file.name() : "preview." + (file.contentType().equals("image/png") ? "png" : "jpg");
        return response.contentType(small == null ? MediaType.APPLICATION_OCTET_STREAM : MediaType.valueOf(file.contentType()))
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                        .filename(name, StandardCharsets.UTF_8).build()))
                .body(small == null ? file.bytes() : small);
    }

    /** A validator for the exact immutable upload, still subject to read authorization. */
    public static String originalTag(UUID actor, UUID version) {
        return tag(actor, version, false);
    }

    private static String tag(UUID actor, UUID version, boolean preview) {
        // A preview may fall back to the original under load, so its validator is weak.
        var digest = ApiRequest.sha256(actor + ":" + version + (preview ? ":preview-v1" : ":original"));
        return (preview ? "W/\"" : "\"") + version + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(digest) + "\"";
    }

    private static UUID matchingVersion(UUID actor, boolean preview, String previous) {
        if (previous == null) return null;
        int offset = preview ? 3 : 1;
        if (previous.length() != offset + 36 + 1 + 43 + 1) return null;
        try {
            UUID id = UUID.fromString(previous.substring(offset, offset + 36));
            return tag(actor, id, preview).equals(previous) ? id : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
