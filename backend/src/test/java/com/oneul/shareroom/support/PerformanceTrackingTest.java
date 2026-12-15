package com.oneul.shareroom.support;

import com.oneul.shareroom.support.ServicePerformance.Channel;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class PerformanceTrackingTest {
    @Test void filtersPrivatePagesAndCountsOnlyDocumentEntries() throws Exception {
        var service = mock(ServicePerformance.class);
        var tracking = new PerformanceTracking(service);
        var request = new MockHttpServletRequest("GET","/operations");
        var response = new MockHttpServletResponse();
        tracking.doFilter(request,response,(req,res) -> {});
        assertThat(response.getHeader("X-Robots-Tag")).contains("noindex");
        request.setRequestURI("/");
        request.addHeader("User-Agent","Chrome");
        request.addHeader("Sec-Fetch-Dest","document");
        request.addHeader("Referer","https://chatgpt.com/c/private");
        request.getSession().setAttribute("skipLoginReturn", true);
        tracking.doFilter(request,response,(req,res) -> {});
        verifyNoInteractions(service);
        tracking.doFilter(request,response,(req,res) -> {});
        verify(service).recordEntry(Channel.CHATGPT);
        verify(service).startVisit(request.getSession(),Channel.CHATGPT);
        verify(service).recordVisitor(eq(Channel.CHATGPT), any());
        var visitor = response.getCookie("sr_visitor");
        assertThat(visitor.isHttpOnly() && visitor.getSecure()).isTrue();
        assertThat(visitor.getMaxAge()).isEqualTo(2592000);
        request.addHeader("DNT","1");
        tracking.doFilter(request,response,(req,res) -> {});
        verifyNoMoreInteractions(service);
    }

    @Test void acceptsCategoriesNotArbitraryHosts() {
        assertThat(PerformanceTracking.channel("/","BlackMango",null,"local")).isEqualTo(Channel.BLACKMANGO);
        assertThat(PerformanceTracking.channel("/",null,"https://www.mangomarket.ai.kr/service/x","local")).isEqualTo(Channel.BLACKMANGO);
        assertThat(PerformanceTracking.channel("/",null,"https://mangomarket.ai.kr.example.com","local")).isEqualTo(Channel.OTHER);
        assertThat(PerformanceTracking.channel("/",null,"https://notgoogle.com/path","local")).isEqualTo(Channel.OTHER);
        assertThat(PerformanceTracking.channel("/",null,"https://gemini.google.com/","local")).isEqualTo(Channel.GEMINI);
        assertThat(PerformanceTracking.channel("/","chatgpt.com",null,"local")).isEqualTo(Channel.CHATGPT);
        assertThat(PerformanceTracking.channel("/invite","google",null,"local")).isEqualTo(Channel.INVITE);
        assertThat(PerformanceTracking.channel("/","arbitrary","broken url","local")).isEqualTo(Channel.DIRECT);
    }

    @Test void signupWindowIsFixedAndCreditedToTheEntryDay() {
        var db = mock(JdbcTemplate.class);
        var clock = mock(Clock.class);
        var service = new ServicePerformance(db, clock);
        var session = new org.springframework.mock.web.MockHttpSession();
        long midnight = java.time.Instant.parse("2026-12-15T15:00:00Z").toEpochMilli();
        when(clock.millis()).thenReturn(midnight - 1, midnight, midnight + 1, midnight, midnight + 1800000);
        service.startVisit(session,Channel.BLACKMANGO);
        service.startVisit(session,Channel.BLACKMANGO);
        service.finishVisit(session,java.util.UUID.randomUUID(),true);
        service.startVisit(session,Channel.BLACKMANGO);
        service.finishVisit(session,java.util.UUID.randomUUID(),true);
        verify(db,times(2)).update(startsWith("WITH overall"), any(), any(), eq("BLACKMANGO"));
        verify(db).update(startsWith("WITH new_signup"),eq("BLACKMANGO"),any(),eq(java.time.LocalDate.parse("2026-12-15")));
        verifyNoMoreInteractions(db);
    }

    @Test void samplingFailureDoesNotFailProductRequest() {
        var db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenThrow(new IllegalStateException());
        var service = new ServicePerformance(db, Clock.systemUTC());
        service.recordEntry(Channel.DIRECT);
        service.recordActivity(java.util.UUID.randomUUID());
    }
}
