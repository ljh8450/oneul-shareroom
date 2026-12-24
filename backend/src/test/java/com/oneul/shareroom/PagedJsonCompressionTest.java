package com.oneul.shareroom;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

class PagedJsonCompressionTest {
    private static final String ROOM = "/api/friends/0bafe152-a7de-4002-a818-a0ac8aed194c/chat";

    private MockHttpServletResponse serve(String method, String path, String accepted, int status,
                                          String type, byte[] body) throws Exception {
        var request = new MockHttpServletRequest(method, path);
        if (accepted != null) request.addHeader("Accept-Encoding", accepted);
        var response = new MockHttpServletResponse();
        new PagedJsonCompression().doFilter(request, response, (req, res) -> {
            response.setStatus(status);
            res.setContentType(type);
            response.setHeader("Cache-Control","private, no-store");
            res.setContentLength(body.length);
            res.getOutputStream().write(body);
            res.flushBuffer();
        });
        return response;
    }

    @Test void negotiationPreservesBytesAndPrivacy() throws Exception {
        byte[] body = ("{\"body\":\"" + "새 메시지".repeat(500) + "\"}").getBytes(StandardCharsets.UTF_8);
        for (String path : new String[]{ROOM, ROOM.replace("friends","teams"), "/api/planner/tasks","/api/today/unplanned"}) {
            var res = serve("GET", path, "br, GZip, deflate",200,"application/json;charset=UTF-8", body);
            assertThat(res.getHeader("Vary")).isEqualTo("Accept-Encoding");
            assertThat(res.getHeader("Cache-Control")).isEqualTo("private, no-store");
            assertThat(res.getHeader("Content-Encoding")).isEqualTo("gzip");
            assertThat(res.getContentLength()).isEqualTo(res.getContentAsByteArray().length).isLessThan(body.length);
            try (var stream = new GZIPInputStream(new ByteArrayInputStream(res.getContentAsByteArray()))) {
                assertThat(stream.readAllBytes()).isEqualTo(body);
            }
        }
    }

    @Test void keepsIdentityForErrorsSmallBodiesAndExcludedRequests() throws Exception {
        byte[] large = new byte[1400];
        for (String encoding : new String[]{null,"br","*","gzip;q=0","gzip, gzip;q=0","xgzip"}) {
            var identity = serve("GET", ROOM, encoding,200,"application/json",large);
            assertThat(identity.getHeader("Content-Encoding")).isNull();
            assertThat(identity.getContentAsByteArray()).isEqualTo(large);
        }
        for (String path : new String[]{"/api/csrf", "/api/me", "/api/friends/invitations", ROOM+"/files/123",
                "/api/today", "/api/friends/entry", "/api/billing"}) {
            assertThat(serve("GET",path,"gzip",200,"application/json",large).getHeader("Content-Encoding")).isNull();
        }
        assertThat(serve("POST", ROOM,"gzip",200,"application/json",large).getHeader("Content-Encoding")).isNull();
        assertThat(serve("GET", ROOM,"gzip",403,"application/json",large).getHeader("Content-Encoding")).isNull();
        assertThat(serve("GET", ROOM,"gzip",200,"application/octet-stream",large).getHeader("Content-Encoding")).isNull();
        for (int n : new int[]{0,1023,1024}) {
            var res = serve("GET", ROOM,"gzip",200,"application/json",new byte[n]);
            assertThat(res.containsHeader("Content-Encoding")).isEqualTo(n==1024);
            if (n<1024) assertThat(res.getContentAsByteArray()).hasSize(n);
        }
    }
}
