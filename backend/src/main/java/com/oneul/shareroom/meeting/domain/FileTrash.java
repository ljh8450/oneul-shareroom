package com.oneul.shareroom.meeting.domain;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

// Both jobs use the same PostgreSQL precision and the same half-open recovery window.
public record FileTrash(List<Item> items, String nextCursor, Instant serverTime) {
    private static final Duration RETENTION = Duration.ofDays(30);

    public static Instant cutoff(Instant now) {
        return now.truncatedTo(ChronoUnit.MICROS).minus(RETENTION);
    }

    public record Item(UUID id, String name, int versionCount, Instant revokedAt, Instant expiresAt) {
        public Item(UUID id, String name, int count, Instant revokedAt) {
            this(id, name, count, revokedAt, revokedAt.plus(RETENTION));
        }
    }
}
