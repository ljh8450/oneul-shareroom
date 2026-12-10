package com.oneul.shareroom.meeting.domain;

import java.util.List;
import java.util.function.Function;

import com.oneul.shareroom.api.ApiFailure;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

public record CatalogPage<T>(List<T> items, String nextCursor) {
    public <R> CatalogPage<R> map(Function<T, R> mapper) {
        return new CatalogPage<>(items.stream().map(mapper).toList(), nextCursor);
    }
    public static <T> CatalogPage<T> of(List<T> rows, int limit, Function<T, String> cursor) {
        var items = rows.stream().limit(limit).toList();
        return new CatalogPage<>(items, rows.size() > limit ? cursor.apply(items.getLast()) : null);
    }

    public static int limit(String value) {
        int number = positiveInteger(value);
        if (number > 100) throw new ApiFailure(VALIDATION_FAILED);
        return number;
    }

    public static int positiveInteger(String value) {
        try {
            int number = Integer.parseInt(value);
            if (number > 0) return number;
        } catch (NumberFormatException ignored) {
        }
        throw new ApiFailure(VALIDATION_FAILED);
    }
}
