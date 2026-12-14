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
        request.addHeader("DNT","1");
        tracking.doFilter(request,response,(req,res) -> {});
        verifyNoMoreInteractions(service);
    }

    @Test void acceptsCategoriesNotArbitraryHosts() {
        assertThat(PerformanceTracking.channel("/",null,"https://notgoogle.com/path","local")).isEqualTo(Channel.OTHER);
        assertThat(PerformanceTracking.channel("/",null,"https://gemini.google.com/","local")).isEqualTo(Channel.GEMINI);
        assertThat(PerformanceTracking.channel("/","chatgpt.com",null,"local")).isEqualTo(Channel.CHATGPT);
        assertThat(PerformanceTracking.channel("/invite","google",null,"local")).isEqualTo(Channel.INVITE);
        assertThat(PerformanceTracking.channel("/","arbitrary","broken url","local")).isEqualTo(Channel.DIRECT);
    }

    @Test void samplingFailureDoesNotFailProductRequest() {
        var db = mock(JdbcTemplate.class);
        when(db.update(anyString(), any(Object[].class))).thenThrow(new IllegalStateException());
        var service = new ServicePerformance(db, Clock.systemUTC());
        service.recordEntry(Channel.DIRECT);
        service.recordActivity(java.util.UUID.randomUUID());
    }
}
