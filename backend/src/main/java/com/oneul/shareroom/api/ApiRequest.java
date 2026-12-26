package com.oneul.shareroom.api;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.regex.Pattern;

import com.oneul.shareroom.auth.AccountOidcUser;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

public final class ApiRequest {
    private static final Pattern UUID_FORMAT = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern DATE_TIME = Pattern.compile(
            "(?i)[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?(?:Z|[+-][0-9]{2}:[0-9]{2})");
    private static final Instant FIRST_UTC_YEAR = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant AFTER_LAST_UTC_YEAR = Instant.parse("+10000-01-01T00:00:00Z");

    private ApiRequest() {
    }

    public static UUID accountId(AccountOidcUser user) {
        if (user == null) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        return user.getAccountId();
    }

    public static UUID parseUuid(String value) {
        if (!UUID_FORMAT.matcher(value).matches()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return UUID.fromString(value);
    }

    public static UUID optionalUuid(String value) {
        return value == null ? null : parseUuid(value);
    }

    public static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    public static String requiredText(String value, int maxLength) {
        String text = value.strip();
        if (text.isEmpty()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return boundedText(text, maxLength);
    }

    public static String boundedText(String text, int maxLength) {
        if (text.codePointCount(0, text.length()) > maxLength
                || text.codePoints().anyMatch(codePoint -> codePoint == 0
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return text;
    }

    public static int expectedVersion(JsonNode body) {
        JsonNode version = body.path("expectedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToInt() || version.asInt() < 1) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return version.asInt();
    }

    public static void requireObjectSize(JsonNode body, int fields) {
        if (body == null || !body.isObject() || body.size() != fields) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    public static String stringValue(JsonNode value) {
        if (!value.isString()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return value.asString();
    }

    public static Instant timestamp(JsonNode value) {
        if (value.isNull()) {
            return null;
        }
        return parseTimestamp(stringValue(value));
    }

    public static Instant parseTimestamp(String text) {
        if (!DATE_TIME.matcher(text).matches()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        try {
            Instant instant = OffsetDateTime.parse(text).toInstant();
            if (instant.isBefore(FIRST_UTC_YEAR) || !instant.isBefore(AFTER_LAST_UTC_YEAR)) {
                throw new ApiFailure(VALIDATION_FAILED);
            }
            return instant.truncatedTo(ChronoUnit.MICROS);
        } catch (DateTimeParseException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    public static String httpsUrl(String value) {
        if (value.codePointCount(0, value.length()) > 2048 || !value.startsWith("https://")
                || value.codePoints().anyMatch(c -> c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getPort() > 65535) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return value;
    }

    public static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }
}
