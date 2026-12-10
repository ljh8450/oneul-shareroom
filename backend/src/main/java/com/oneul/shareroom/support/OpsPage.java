package com.oneul.shareroom.support;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.UUID;
import java.util.function.Function;

import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;

public record OpsPage(Timestamp before, UUID beforeId, int limit) {
    private static final Instant FIRST = Instant.parse("0001-01-01T00:00:00Z");
    private static final Instant LAST = Instant.parse("9999-12-31T23:59:59Z");
    public static OpsPage parse(String cursor, String limit) {
        try {
            int size = Integer.parseInt(limit);
            if (size < 1 || size > 100) throw new ApiFailure(VALIDATION_FAILED);
            if (cursor == null) {
                return new OpsPage(Timestamp.from(LAST),
                        UUID.fromString("ffffffff-ffff-ffff-ffff-ffffffffffff"), size);
            }
            String[] parts = cursor.split("/", -1);
            if (parts.length != 2 || cursor.length() > 80) throw new ApiFailure(VALIDATION_FAILED);
            Instant time = Instant.parse(parts[0]);
            if (time.isBefore(FIRST) || time.isAfter(LAST)) throw new ApiFailure(VALIDATION_FAILED);
            return new OpsPage(Timestamp.from(time), parseUuid(parts[1]), size);
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    public <T> Page<T> page(List<T> rows, Function<T, Instant> time, Function<T, UUID> id) {
        var items = rows.stream().limit(limit).toList();
        if (rows.size() <= limit) return new Page<>(items, null);
        var cursor = items.getLast();
        return new Page<>(items, time.apply(cursor) + "/" + id.apply(cursor));
    }

    public record Page<T>(List<T> items, String nextCursor) {}
}
