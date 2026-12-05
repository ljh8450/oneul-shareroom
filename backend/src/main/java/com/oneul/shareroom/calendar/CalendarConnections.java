package com.oneul.shareroom.calendar;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.*;
import java.util.*;

@Service
class CalendarConnections {
    private final JdbcTemplate jdbc;
    private final GoogleCalendar google;
    private final Clock clock;

    CalendarConnections(JdbcTemplate jdbc, GoogleCalendar google, Clock clock) {
        this.jdbc = jdbc;
        this.google = google;
        this.clock = clock;
    }

    record Authorization(UUID requestId, String authorizationUrl, Instant expiresAt) {}

    record Connection(UUID id, String provider, String status, Instant lastSyncedAt) {}

    record Item(
            UUID id,
            UUID connectionId,
            String title,
            Instant startsAt,
            Instant endsAt,
            boolean allDay) {}

    private void lock(UUID owner) {
        if (jdbc.queryForList(
                        "SELECT id FROM accounts WHERE id=? AND deleted_at IS NULL FOR KEY SHARE",
                        UUID.class,
                        owner)
                .isEmpty()) throw new ApiFailure(AUTH_REQUIRED);
        // Consent, sync and disconnect serialize without blocking unrelated planner writes during Google I/O.
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 55))",
                (row, index) -> true, owner.toString());
    }

    @Transactional
    public Authorization begin(UUID owner, String session) {
        lock(owner);
        UUID state = UUID.randomUUID();
        String verifier = UUID.randomUUID().toString() + UUID.randomUUID();
        Instant expires = clock.instant().plusSeconds(600);
        String url =
                google.authorization(
                        state,
                        Base64.getUrlEncoder()
                                .withoutPadding()
                                .encodeToString(ApiRequest.sha256(verifier)));
        jdbc.update(
                """
                INSERT INTO calendar_consent VALUES (?,?,?,?,?) ON CONFLICT(owner_id) DO UPDATE
                SET state=EXCLUDED.state,session_hash=EXCLUDED.session_hash,verifier=EXCLUDED.verifier,expires_at=EXCLUDED.expires_at
                """,
                owner,
                state,
                ApiRequest.sha256(session),
                verifier,
                Timestamp.from(expires));
        return new Authorization(state, url, expires);
    }

    @Transactional
    public UUID finish(UUID owner, String session, UUID state, String code) {
        lock(owner);
        var pending =
                jdbc.queryForList(
                        """
                        DELETE FROM calendar_consent WHERE owner_id=? AND session_hash=? AND state=? AND expires_at>? RETURNING verifier
                        """,
                        String.class,
                        owner,
                        ApiRequest.sha256(session),
                        state,
                        Timestamp.from(clock.instant()));
        if (pending.isEmpty() || code == null || code.isBlank()) return null;
        byte[] credential;
        try {
            credential = google.encrypt(owner, google.exchange(code, pending.getFirst()));
        } catch (ApiFailure failed) {
            return null;
        }
        // A fresh consent may select another Google account. Discard its predecessor's snapshot.
        jdbc.update("DELETE FROM calendar_connections WHERE owner_id=?", owner);
        UUID id = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO calendar_connections(id,owner_id,credential,status)"
                    + " VALUES(?,?,?,'CONNECTED')",
                id,
                owner,
                credential);
        return id;
    }

    List<Connection> list(UUID owner) {
        return jdbc.query(
                "SELECT id,status,last_synced_at FROM calendar_connections WHERE owner_id=?",
                (rs, n) -> {
                    var last = rs.getTimestamp(3);
                    return new Connection(
                            rs.getObject(1, UUID.class),
                            "GOOGLE",
                            rs.getString(2),
                            last == null ? null : last.toInstant());
                },
                owner);
    }

    List<Item> day(UUID owner, LocalDate date) {
        var start = date.atStartOfDay(ZoneId.of("Asia/Seoul"));
        return jdbc.query(
                """
                SELECT i.id,c.id,i.title,i.starts_at,i.ends_at,i.all_day FROM calendar_items i
                JOIN calendar_connections c ON c.id=i.connection_id WHERE owner_id=? AND starts_at<? AND ends_at>?
                ORDER BY starts_at,i.id
                """,
                (r, n) ->
                        new Item(
                                r.getObject(1, UUID.class),
                                r.getObject(2, UUID.class),
                                r.getString(3),
                                r.getTimestamp(4).toInstant(),
                                r.getTimestamp(5).toInstant(),
                                r.getBoolean(6)),
                owner,
                Timestamp.from(start.plusDays(1).toInstant()),
                Timestamp.from(start.toInstant()));
    }

    @Transactional
    public Connection sync(UUID owner, UUID id) {
        lock(owner);
        var credentials =
                jdbc.queryForList(
                        "SELECT credential FROM calendar_connections WHERE id=? AND owner_id=? FOR"
                            + " UPDATE",
                        byte[].class,
                        id,
                        owner);
        if (credentials.isEmpty()) throw new ApiFailure(NOT_FOUND);
        List<GoogleCalendar.Item> items;
        try {
            items = google.events(google.decrypt(owner, credentials.getFirst()), clock.instant());
        } catch (ApiFailure | DateTimeException failed) {
            jdbc.update("UPDATE calendar_connections SET status='ERROR' WHERE id=?", id);
            return list(owner).getFirst();
        }
        UUID tag = UUID.randomUUID();
        jdbc.batchUpdate(
                """
                INSERT INTO calendar_items(connection_id,external_id,title,starts_at,ends_at,all_day,sync_tag)
                VALUES(?,?,?,?,?,?,?) ON CONFLICT(connection_id,external_id) DO UPDATE SET title=EXCLUDED.title,
                starts_at=EXCLUDED.starts_at,ends_at=EXCLUDED.ends_at,all_day=EXCLUDED.all_day,sync_tag=EXCLUDED.sync_tag
                """,
                items,
                250,
                (stmt, item) -> {
                    stmt.setObject(1, id);
                    stmt.setString(2, item.externalId());
                    stmt.setString(3, item.title());
                    stmt.setTimestamp(4, Timestamp.from(item.start()));
                    stmt.setTimestamp(5, Timestamp.from(item.end()));
                    stmt.setBoolean(6, item.allDay());
                    stmt.setObject(7, tag);
                });
        jdbc.update("DELETE FROM calendar_items WHERE connection_id=? AND sync_tag<>?", id, tag);
        jdbc.update(
                "UPDATE calendar_connections SET status='CONNECTED',last_synced_at=? WHERE id=?",
                Timestamp.from(clock.instant()),
                id);
        return list(owner).getFirst();
    }

    @Transactional
    public void disconnect(UUID owner, UUID id) {
        lock(owner);
        if (jdbc.update("DELETE FROM calendar_connections WHERE owner_id=? AND id=?", owner, id)
                == 0) throw new ApiFailure(NOT_FOUND);
        jdbc.update("DELETE FROM calendar_consent WHERE owner_id=?", owner);
    }
}
