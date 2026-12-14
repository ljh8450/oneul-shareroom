package com.oneul.shareroom.meeting.web;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import org.springframework.web.multipart.MultipartFile;

import static com.oneul.shareroom.api.ApiFailure.Reason.FILE_TOO_LARGE;
import static com.oneul.shareroom.api.ApiFailure.Reason.FILE_TYPE_UNSUPPORTED;
import static com.oneul.shareroom.api.ApiFailure.Reason.SERVER_ERROR;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.requiredText;

final class UploadInput {
    private UploadInput() {}

    static final int MAX_BYTES = 10 * 1024 * 1024;
    private static final byte[] PNG_HEADER = HexFormat.of().parseHex("89504e470d0a1a0a0000000d49484452");
    private static final byte[] PNG_END = HexFormat.of().parseHex("0000000049454e44ae426082");
    private static final byte[] JPEG_HEADER = HexFormat.of().parseHex("ffd8ff");
    private static final byte[] JPEG_END = HexFormat.of().parseHex("ffd9");

    static AttachmentUpload read(MultipartFile file, AttachmentUpload.Scope scope, UUID meetingId, AttachmentUpload.Kind kind) {
        if ((scope == AttachmentUpload.Scope.MEETING) != (meetingId != null)) throw new ApiFailure(VALIDATION_FAILED);
        String filename = file.getOriginalFilename();
        if (filename == null || filename.codePoints().anyMatch(Character::isISOControl)
                || filename.contains("/") || filename.contains("\\")) throw new ApiFailure(VALIDATION_FAILED);
        String name = requiredText(filename, 255);
        if (file.getSize() > MAX_BYTES) throw new ApiFailure(FILE_TOO_LARGE);
        if (file.isEmpty()) throw new ApiFailure(VALIDATION_FAILED);
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException error) {
            throw new ApiFailure(SERVER_ERROR);
        }
        String lower = name.toLowerCase(Locale.ROOT);
        String type = switch (lower.substring(lower.lastIndexOf('.') + 1)) {
            case "png" -> png(bytes) ? "image/png" : null;
            case "jpg", "jpeg" -> jpeg(bytes) ? "image/jpeg" : null;
            case "pdf" -> pdf(bytes) ? "application/pdf" : null;
            case "txt" -> text(bytes) ? "text/plain" : null;
            case "md" -> text(bytes) ? "text/markdown" : null;
            case "csv" -> text(bytes) ? "text/csv" : null;
            case "json" -> json(bytes) ? "application/json" : null;
            case "webp" -> webp(bytes) ? "image/webp" : null;
            default -> null;
        };
        if (lower.lastIndexOf('.') <= 0 || type == null || (kind == AttachmentUpload.Kind.CAPTURE && !type.equals("image/jpeg") && !type.equals("image/png"))) {
            throw new ApiFailure(FILE_TYPE_UNSUPPORTED);
        }
        try {
            String checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            return new AttachmentUpload(scope, meetingId, kind, name, type, bytes, checksum);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static final tools.jackson.databind.ObjectMapper JSON = tools.jackson.databind.json.JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    private static boolean json(byte[] bytes) {
        if (!text(bytes)) return false;
        try {
            return !JSON.readTree(bytes).isMissingNode();
        } catch (tools.jackson.core.JacksonException invalid) {
            return false;
        }
    }

    private static boolean webp(byte[] bytes) {
        if (bytes.length < 26) return false;
        var buf = ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (buf.getInt(4) != bytes.length - 8 || buf.getInt(16) <= 0 || buf.getInt(16) > bytes.length - 20
                || !startsWith(bytes, "RIFF".getBytes(StandardCharsets.US_ASCII))) return false;
        return switch (new String(bytes, 8, 8, StandardCharsets.US_ASCII)) {
            case "WEBPVP8 " -> bytes.length >= 30 && bytes[23] == (byte) 0x9d && bytes[24] == 1 && bytes[25] == 42;
            case "WEBPVP8L" -> bytes[20] == 0x2f;
            case "WEBPVP8X" -> buf.getInt(16) == 10 && bytes.length > 38;
            default -> false;
        };
    }

    private static boolean png(byte[] bytes) {
        return bytes.length >= 45 && startsWith(bytes, PNG_HEADER)
                && Arrays.equals(bytes, bytes.length - PNG_END.length, bytes.length, PNG_END, 0, PNG_END.length)
                && ByteBuffer.wrap(bytes).getInt(16) > 0 && ByteBuffer.wrap(bytes).getInt(20) > 0;
    }

    private static boolean jpeg(byte[] bytes) {
        return bytes.length > 8 && startsWith(bytes, JPEG_HEADER)
                && Arrays.equals(bytes, bytes.length - JPEG_END.length, bytes.length, JPEG_END, 0, JPEG_END.length);
    }

    private static boolean pdf(byte[] bytes) {
        if (!startsWith(bytes, "%PDF-".getBytes(StandardCharsets.US_ASCII))) return false;
        int start = Math.max(0, bytes.length - 64);
        return new String(bytes, start, bytes.length - start, StandardCharsets.US_ASCII).stripTrailing().endsWith("%%EOF");
    }

    private static boolean text(byte[] bytes) {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).chars()
                    .noneMatch(c -> Character.isISOControl(c) && c != '\t' && c != '\n' && c != '\r');
        } catch (CharacterCodingException invalid) {
            return false;
        }
    }

    private static boolean startsWith(byte[] bytes, byte[] prefix) {
        return bytes.length >= prefix.length && Arrays.equals(bytes, 0, prefix.length, prefix, 0, prefix.length);
    }
}
