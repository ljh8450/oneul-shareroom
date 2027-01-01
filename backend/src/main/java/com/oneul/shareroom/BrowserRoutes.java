package com.oneul.shareroom;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class BrowserRoutes {
    static final String MEMBER_HOME = BrowserRoutes.class.getName() + ".memberHome";
    @GetMapping("/")
    String home(HttpServletRequest request, HttpServletResponse response) {
        // Only the static shell is reusable. Visits with attribution, consent,
        // credentials or a session must still reach the server every time.
        if ("GET".equals(request.getMethod()) && "document".equals(request.getHeader("Sec-Fetch-Dest"))
                && request.getQueryString() == null && request.getHeader(HttpHeaders.AUTHORIZATION) == null
                && request.getUserPrincipal() == null && request.getSession(false) == null
                && anonymousCookies(request) && !response.containsHeader(HttpHeaders.SET_COOKIE)) {
            response.setHeader(HttpHeaders.CACHE_CONTROL, "private, max-age=60, must-revalidate");
            response.addHeader(HttpHeaders.VARY, "Cookie, Authorization");
            // Reuse the same anonymous admission decision for the public links.
            // No identity or session data travels with the document.
            response.addHeader("Server-Timing", "guest-home");
        } else if ("GET".equals(request.getMethod()) && request.getUserPrincipal() != null
                && "document".equals(request.getHeader("Sec-Fetch-Dest"))) {
            // A new tab has no sessionStorage hint. Start only the code downloads.
            response.addHeader("Server-Timing", "app");
            request.setAttribute(MEMBER_HOME, true);
        }
        return openApp();
    }

    private static boolean anonymousCookies(HttpServletRequest request) {
        var headers = request.getHeaders(HttpHeaders.COOKIE);
        return !headers.hasMoreElements()
                || ("sr_analytics_v1=no".equals(headers.nextElement()) && !headers.hasMoreElements());
    }

    @GetMapping({"/invite", "/today", "/planner", "/teams", "/friends", "/friends/study", "/notifications", "/inbox", "/profile", "/support", "/operations", "/teams/{teamId}",
            "/personal-reminders/{id}", "/teams/{teamId}/meetings/{meetingId}", "/teams/{teamId}/meetings/{meetingId}/finalize"})
    String openApp() {
        return "forward:/index.html";
    }
}
