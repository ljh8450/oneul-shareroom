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
        var tracking = new PerformanceTracking(service, Clock.systemUTC());
        var request = new MockHttpServletRequest("GET","/operations");
        var response = new MockHttpServletResponse();
        tracking.doFilter(request,response,(req,res) -> {});
        assertThat(response.getHeader("X-Robots-Tag")).contains("noindex");
        request.setRequestURI("/teams");
        response = new MockHttpServletResponse();
        tracking.doFilter(request,response,(req,res) -> {});
        assertThat(response.getHeader("X-Robots-Tag")).contains("noindex");
        request.setRequestURI("/");
        request.addHeader("User-Agent","Chrome");
        request.addHeader("Sec-Fetch-Dest","document");
        request.addHeader("Referer","https://chatgpt.com/c/private");
        tracking.doFilter(request,response,(req,res) -> {});
        verifyNoInteractions(service);
        assertThat(response.getCookie("sr_visitor")).isNull();
        request.setCookies(new jakarta.servlet.http.Cookie("sr_analytics_v1","yes"));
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

    @Test void withdrawalClearsLegacyVisitorAndBlocksMeasurement() throws Exception {
        var service = mock(ServicePerformance.class);
        var request = new MockHttpServletRequest("GET","/");
        request.addHeader("User-Agent","Chrome");
        request.addHeader("Sec-Fetch-Dest","document");
        request.setCookies(new jakarta.servlet.http.Cookie("sr_analytics_v1","no"),
                new jakarta.servlet.http.Cookie("sr_visitor",java.util.UUID.randomUUID().toString()));
        var response = new MockHttpServletResponse();
        new PerformanceTracking(service,Clock.systemUTC()).doFilter(request,response,(req,res) -> {});
        assertThat(response.getCookie("sr_visitor").getMaxAge()).isZero();
        verifyNoInteractions(service);
    }

    @Test void excludedVisitNeverCreatesVisitorCookieAndDoesNotMaskNextSource() throws Exception {
        var service = mock(ServicePerformance.class);
        var clock = mock(Clock.class);
        var filter = new PerformanceTracking(service,clock);
        var req = new MockHttpServletRequest("GET","/invite");
        req.addHeader("User-Agent","Chrome");
        req.addHeader("Sec-Fetch-Dest","document");
        var res = new MockHttpServletResponse();
        req.setCookies(new jakarta.servlet.http.Cookie("sr_analytics_v1","yes"));
        req.setParameter("utm_source","google");
        req.addHeader("Referer","https://www.mangomarket.ai.kr/landing");
        filter.doFilter(req,res,(r,s) -> {});
        req.removeHeader("Referer");
        req.removeParameter("utm_source");
        req.setRequestURI("/today");
        filter.doFilter(req,res,(r,s) -> {});
        assertThat(res.getCookie("sr_visitor")).isNull();
        verifyNoInteractions(service);
        req.setParameter("utm_source","chatgpt");
        filter.doFilter(req,res,(r,s) -> {});
        verify(service).recordEntry(Channel.CHATGPT);
        verify(service).startVisit(req.getSession(),Channel.CHATGPT);
        verify(service).recordVisitor(eq(Channel.CHATGPT),any());

        req.removeParameter("utm_source");
        req.setParameter("no_analytics","1");
        filter.doFilter(req,res,(r,s) -> {});
        req.removeParameter("no_analytics");
        filter.doFilter(req,res,(r,s) -> {});
        verifyNoMoreInteractions(service);
        when(clock.millis()).thenReturn(1800000L);
        filter.doFilter(req,res,(r,s) -> {});
        verify(service).recordEntry(Channel.DIRECT);
    }

    @Test void excludedChannelAndOldLoginWindowCannotWriteSamples() {
        var db = mock(JdbcTemplate.class);
        var service = new ServicePerformance(db,Clock.systemUTC());
        var session = new org.springframework.mock.web.MockHttpSession();
        var id = java.util.UUID.randomUUID();
        service.recordEntry(Channel.BLACKMANGO);
        service.recordVisitor(Channel.BLACKMANGO,id);
        service.startVisit(session,Channel.BLACKMANGO);
        session.setAttribute("signupWindowSource","BLACKMANGO");
        session.setAttribute("signupWindowStart",System.currentTimeMillis());
        service.finishVisit(session,id,true);
        verifyNoInteractions(db);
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

    @Test void discordUsesExplicitSourceOrKnownReferrerHostsOnly() {
        assertThat(PerformanceTracking.channel("/", "Discord", "https://x.com/", "local")).isEqualTo(Channel.DISCORD);
        for (String host : java.util.List.of("discord.com", "canary.discord.com", "discord.gg", "discordapp.com")) {
            assertThat(PerformanceTracking.channel("/today", null, "https://" + host + "/channels/123", "local"))
                    .isEqualTo(Channel.DISCORD);
        }
        assertThat(PerformanceTracking.channel("/", null, "https://notdiscord.com/", "local")).isEqualTo(Channel.OTHER);
        assertThat(PerformanceTracking.channel("/", null, "https://discord.com.example.org/", "local")).isEqualTo(Channel.OTHER);
        assertThat(PerformanceTracking.channel("/", "social", "https://discord.com/", "local")).isEqualTo(Channel.SOCIAL);
        assertThat(PerformanceTracking.channel("/invite", "discord", null, "local")).isEqualTo(Channel.INVITE);
    }

    @Test void discordPreviewAndPrivacyExclusionsNeverCreateSamples() throws Exception {
        var service = mock(ServicePerformance.class);
        var filter = new PerformanceTracking(service, Clock.systemUTC());
        var req = new MockHttpServletRequest("GET", "/");
        req.addHeader("Sec-Fetch-Dest", "document");
        req.setParameter("utm_source", "discord");
        req.setCookies(new jakarta.servlet.http.Cookie("sr_analytics_v1", "yes"));
        var res = new MockHttpServletResponse();
        req.addHeader("User-Agent", "Discordbot/2.0");
        filter.doFilter(req, res, (r,s) -> {});
        req.removeHeader("User-Agent");
        req.addHeader("User-Agent", "Chrome");
        req.addHeader("Sec-GPC", "1");
        filter.doFilter(req, res, (r,s) -> {});
        req.removeHeader("Sec-GPC");
        req.setParameter("no_analytics", "1");
        filter.doFilter(req, res, (r,s) -> {});
        req.removeParameter("no_analytics");
        req.addParameter("utm_source", "blackmango");
        filter.doFilter(req, res, (r,s) -> {});
        assertThat(res.getCookie("sr_visitor")).isNull();
        verifyNoInteractions(service);
    }

    @Test void signupWindowIsFixedAndCreditedToTheEntryDay() {
        var db = mock(JdbcTemplate.class);
        var clock = mock(Clock.class);
        var service = new ServicePerformance(db, clock);
        var session = new org.springframework.mock.web.MockHttpSession();
        long midnight = java.time.Instant.parse("2026-12-15T15:00:00Z").toEpochMilli();
        when(clock.millis()).thenReturn(midnight - 1, midnight, midnight + 1, midnight, midnight + 1800000);
        service.startVisit(session,Channel.NAVER);
        service.startVisit(session,Channel.NAVER);
        service.finishVisit(session,java.util.UUID.randomUUID(),true);
        service.startVisit(session,Channel.NAVER);
        service.finishVisit(session,java.util.UUID.randomUUID(),true);
        verify(db,times(2)).update(startsWith("WITH overall"), any(), any(), eq("NAVER"));
        verify(db).update(startsWith("WITH new_signup"),eq("NAVER"),any(),eq(java.time.LocalDate.parse("2026-12-15")));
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
