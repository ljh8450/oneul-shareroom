package com.oneul.shareroom.calendar;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.oneul.shareroom.api.ApiFailure;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.postgresql.PostgreSQLContainer;

import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@Testcontainers
@SpringBootTest(
        properties = {
            "google.client.id=test",
            "google.client.secret=fixture",
            "SHAREROOM_CALENDAR_KEY=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="
        })
class CalendarIntegrationTest {
    @Container @ServiceConnection
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12");

    @Autowired JdbcTemplate jdbc;
    @Autowired CalendarConnections calendars;
    @Autowired ObjectMapper json;
    @MockitoSpyBean GoogleCalendar google;

    @Test
    void consentIsSingleUseAndBoundToOwnerSessionAndExpiry() {
        UUID owner = owner(), other = owner();
        var first = calendars.begin(owner, "s1");
        var auth = URI.create(first.authorizationUrl());
        assertThat(auth.getHost()).isEqualTo("accounts.google.com");
        assertThat(auth.getQuery())
                .contains(
                        "scope=" + GoogleCalendar.SCOPE,
                        "code_challenge_method=S256",
                        "state=" + first.requestId());
        assertThat(calendars.finish(other, "s1", first.requestId(), "not-mine")).isNull();
        assertThat(calendars.finish(owner, "s2", first.requestId(), "wrong-session")).isNull();
        assertThat(calendars.finish(owner, "s1", first.requestId(), null)).isNull();
        assertThat(calendars.finish(owner, "s1", first.requestId(), "replay")).isNull();
        var second = calendars.begin(owner, "s1");
        jdbc.update(
                "UPDATE calendar_consent SET expires_at=now()-interval '1 hour' WHERE owner_id=?",
                owner);
        assertThat(calendars.finish(owner, "s1", second.requestId(), "expired")).isNull();
        verify(google, never()).request(any());
    }

    @Test
    void reconcilesPaginatedSnapshotAndStopsCollectionAfterDisconnect() {
        UUID owner = owner(), other = owner();
        var reads = new AtomicInteger();
        doAnswer(
                        invocation -> {
                            var request = invocation.<HttpRequest.Builder>getArgument(0).build();
                            if (request.method().equals("POST"))
                                return json.readTree(
                                        """
{"scope":"https://www.googleapis.com/auth/calendar.events.readonly","refresh_token":"fixture-secret","access_token":"fixture-access"}
""");
                            assertThat(request.headers().firstValue("Authorization"))
                                    .contains("Bearer fixture-access");
                            assertThat(request.uri().getPath()).endsWith("/primary/events");
                            return switch (reads.incrementAndGet()) {
                                case 1 ->
                                        json.readTree(
                                                """
{"nextPageToken":"two","items":[{"id":"one","summary":"종일","start":{"date":"2030-06-12"},"end":{"date":"2030-06-13"}}]}
""");
                                case 2 -> {
                                    assertThat(request.uri().getQuery()).contains("pageToken=two");
                                    yield json.readTree(
                                            """
{"items":[{"id":"two","summary":"미팅","start":{"dateTime":"2030-06-12T09:00:00+09:00"},"end":{"dateTime":"2030-06-12T10:00:00+09:00"}}]}
""");
                                }
                                case 3 -> throw new ApiFailure(ApiFailure.Reason.SERVER_ERROR);
                                default -> json.readTree("{\"items\":[]}");
                            };
                        })
                .when(google)
                .request(any());
        var consent = calendars.begin(owner, "s");
        var id = calendars.finish(owner, "s", consent.requestId(), "code");
        var stored =
                jdbc.queryForObject(
                        "SELECT credential FROM calendar_connections WHERE id=?", byte[].class, id);
        assertThat(new String(stored, java.nio.charset.StandardCharsets.UTF_8))
                .doesNotContain("fixture-secret");
        assertThatThrownBy(() -> google.decrypt(other, stored)).isInstanceOf(ApiFailure.class);
        assertThat(calendars.sync(owner, id).status()).isEqualTo("CONNECTED");
        var day = LocalDate.parse("2030-06-12");
        assertThat(calendars.day(owner, day))
                .extracting(CalendarConnections.Item::allDay)
                .containsExactly(true, false);
        assertThat(calendars.day(owner, day.plusDays(1))).isEmpty();
        assertThat(calendars.list(other)).isEmpty();
        assertThat(calendars.day(other, day)).isEmpty();
        assertThatThrownBy(() -> calendars.disconnect(other, id)).isInstanceOf(ApiFailure.class);
        assertThat(calendars.sync(owner, id).status()).isEqualTo("ERROR");
        assertThat(calendars.day(owner, day)).hasSize(2);
        assertThat(calendars.sync(owner, id).status()).isEqualTo("CONNECTED");
        assertThat(calendars.day(owner, day)).isEmpty();
        calendars.disconnect(owner, id);
        assertThat(calendars.list(owner)).isEmpty();
        assertThatThrownBy(() -> calendars.sync(owner, id)).isInstanceOf(ApiFailure.class);
        assertThat(reads).hasValue(4);
    }

    private UUID owner() {
        UUID owner = UUID.randomUUID();
        jdbc.update(
                "INSERT INTO accounts(id,oidc_issuer,oidc_subject,display_name)"
                    + " VALUES(?,'test',?,'캘린더')",
                owner,
                owner.toString());
        return owner;
    }
}
