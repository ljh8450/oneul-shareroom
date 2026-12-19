package com.oneul.shareroom.support;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class ApiTrafficTest {
    private final Instant now = Instant.parse("2026-12-14T06:00:00Z");
    @org.junit.jupiter.api.Test
    void lifetimeSurvivesRollingWindow() {
        var source = new ApiTraffic(Clock.fixed(now, ZoneOffset.UTC));
        source.record(now, 404, 12);
        source.record(now.plusSeconds(7200), 500, 18);
        var report = source.report(now.plusSeconds(7200));
        assertThat(report.lifetime()).isEqualTo(new ApiTraffic.Minute(now, 2, 1, 1, 30));
        assertThat(report.minutes().stream().mapToLong(ApiTraffic.Minute::requests).sum()).isOne();
    }

    private final ApiTraffic traffic = new ApiTraffic(Clock.fixed(now, ZoneOffset.UTC));

    @Test
    void beginsAtFirstMeasuredRequestAndWritesOnlyChangedSnapshots() {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var source = new ApiTraffic(Clock.fixed(now, ZoneOffset.UTC),db);
        source.persist();
        org.mockito.Mockito.verifyNoInteractions(db);
        source.record(now.plusSeconds(70),200,9);
        source.persist();
        source.persist();
        org.mockito.Mockito.verify(db).update(org.mockito.ArgumentMatchers.contains("INSERT INTO api_traffic_totals"),
                org.mockito.ArgumentMatchers.any(java.util.UUID.class),
                org.mockito.ArgumentMatchers.eq(java.sql.Timestamp.from(now.plusSeconds(70))),
                org.mockito.ArgumentMatchers.eq(1L),org.mockito.ArgumentMatchers.eq(0L),
                org.mockito.ArgumentMatchers.eq(0L),org.mockito.ArgumentMatchers.eq(9L));
    }

    @Test
    void httpTrafficUsesWallTimeEvenWhenBusinessDatesAreSimulated() throws Exception {
        var db = org.mockito.Mockito.mock(org.springframework.jdbc.core.JdbcTemplate.class);
        var measured = new ApiTraffic(db);
        var before = Instant.now();
        measured.doFilter(new MockHttpServletRequest("GET", "/api/me"),
                new MockHttpServletResponse(), (request,response) -> {});
        measured.persist();
        var start = org.mockito.ArgumentCaptor.forClass(java.sql.Timestamp.class);
        org.mockito.Mockito.verify(db).update(org.mockito.ArgumentMatchers.contains("INSERT INTO api_traffic_totals"),
                org.mockito.ArgumentMatchers.any(java.util.UUID.class),start.capture(),
                org.mockito.ArgumentMatchers.eq(1L), org.mockito.ArgumentMatchers.eq(0L),
                org.mockito.ArgumentMatchers.eq(0L), org.mockito.ArgumentMatchers.anyLong());
        assertThat(start.getValue().toInstant()).isBetween(before,Instant.now());
    }

    @Test
    void countsResponsesWithoutIdentifyingRequestsOrPollingItself() throws Exception {
        for (String url : new String[]{"/api/operator/overview", "/api/teams/123/events", "/actuator/health",
                "/api/planner/personal", "/api/support/tickets", "/api/teams"}) {
            var req = new MockHttpServletRequest("GET", url);
            traffic.doFilter(req, new MockHttpServletResponse(), (in, out) ->
                    ((MockHttpServletResponse) out).setStatus(url.contains("support") ? 503 : url.contains("personal") ? 404 : 200));
        }
        var stats = traffic.report(now);
        assertThat(stats.minutes()).hasSize(1);
        var row = stats.minutes().getFirst();
        assertThat(row.requests()).isEqualTo(3);
        assertThat(row.serverErrors()).isOne();
        assertThat(row.clientErrors()).isOne();
        assertThat(stats.toString()).doesNotContain("personal", "support", "teams");
    }

    @Test
    void rollsOverWithoutCountingOldOrMissingMinutes() {
        traffic.record(now, 201, 7);
        traffic.record(now.plusSeconds(59), 500, 33);
        assertThat(traffic.report(now.plusSeconds(60)).minutes()).containsExactly(
                new ApiTraffic.Minute(now, 2, 0, 1, 40), new ApiTraffic.Minute(now.plusSeconds(60), 0, 0, 0, 0));
        var later = now.plusSeconds(3600);
        assertThat(traffic.report(later).minutes()).hasSize(60).allMatch(m -> m.requests() == 0);
        traffic.record(later, 204, 17);
        traffic.record(now, 500, 29);
        assertThat(traffic.report(later).minutes().getLast()).isEqualTo(new ApiTraffic.Minute(later, 1, 0, 0, 17));
    }
}
