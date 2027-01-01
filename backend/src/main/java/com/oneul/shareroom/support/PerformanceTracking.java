package com.oneul.shareroom.support;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import jakarta.servlet.http.Cookie;
import java.util.regex.Pattern;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.support.ServicePerformance.Channel;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;

@Component
class PerformanceTracking extends OncePerRequestFilter {
    private static final Set<String> ENTRIES = Set.of("/", "/today", "/planner", "/invite");
    private static final Set<String> PRIVATE_ROUTES = Set.of("/today", "/planner", "/teams", "/invite", "/operations",
            "/profile", "/friends", "/friends/study", "/inbox", "/notifications", "/support", "/index.html");
    private static final Pattern BOT = Pattern.compile("bot|crawler|spider|preview|lighthouse|headless", Pattern.CASE_INSENSITIVE);
    private static final Set<String> WRITES = Set.of(
            "POST /api/planner/tasks", "PUT /api/planner/tasks/{taskId}",
            "POST /api/planner/events", "PUT /api/planner/events/{eventId}",
            "PATCH /api/today/tasks/{taskId}", "PUT /api/planner/reflections/{day}",
            "POST /api/teams/{teamId}/meetings/{meetingId}/preparations/{preparationId}/capture",
            "POST /api/teams/{teamId}/meetings/{meetingId}/finalize");
    private final ServicePerformance performance;

    private static final String EXCLUDED_UNTIL = "skipAttributionUntil";
    private final Clock clock;

    PerformanceTracking(ServicePerformance performance, Clock clock) {
        this.clock = clock;
        this.performance = performance;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest req, HttpServletResponse res, FilterChain chain)
            throws ServletException, IOException {
        String path = req.getRequestURI().substring(req.getContextPath().length());
        if (PRIVATE_ROUTES.contains(path) || path.startsWith("/teams/") || path.startsWith("/personal-reminders/")
                || path.startsWith("/api/") || path.startsWith("/oauth2/") || path.startsWith("/login/")) {
            res.setHeader("X-Robots-Tag", "noindex, nofollow");
        }
        boolean entry = "GET".equals(req.getMethod()) && ENTRIES.contains(path)
                && "document".equals(req.getHeader("Sec-Fetch-Dest"));
        boolean consent = ServicePerformance.consented(req);
        if (!consent && ("document".equals(req.getHeader("Sec-Fetch-Dest")) || path.equals("/cookies.html") || entry)) {
            var session = req.getSession(false);
            if (session != null) ServicePerformance.cancelVisit(session);
            if (req.getCookies() != null && Arrays.stream(req.getCookies()).anyMatch(c -> "sr_visitor".equals(c.getName()))) {
                setVisitorCookie(res, "", 0);
            }
        }
        String agent = req.getHeader("User-Agent");
        boolean eligible = entry && agent != null && !BOT.matcher(agent).find()
                && consent
                && req.getParameter("login") == null;
        var source = entry ? channel(path, req.getParameter("utm_source"), req.getHeader("Referer"), req.getServerName()) : null;
        if (eligible && excluded(req, source)) eligible = false;
        var principal = SecurityContextHolder.getContext().getAuthentication();
        // Allocate the existing first-party session before a streamed response commits its headers.
        var visit = eligible && !(principal != null && principal.getPrincipal() instanceof AccountOidcUser)
                ? req.getSession() : null;
        var existing = entry ? req.getSession(false) : null;
        boolean returning = entry && path.equals("/") && existing != null && existing.getAttribute("skipLoginReturn") != null;
        if (entry && path.equals("/") && !returning && !consent && existing != null) {
            req.setAttribute(ServicePerformance.REUSABLE_HOME, true);
        }
        // Consume this before a streamed page commits the session. Only the bare OAuth return is skipped.
        if (returning) existing.removeAttribute("skipLoginReturn");
        if (returning && req.getQueryString() == null && req.getParameter("utm_source") == null) eligible = false;
        UUID visitor = eligible ? visitorId(req, res) : null;
        chain.doFilter(req, res);
        if (res.getStatus() < 200 || res.getStatus() >= 300 || req.isAsyncStarted()) return;

        if (entry) {
            if (!eligible) return;
            if (visit != null) performance.startVisit(visit, source);
            performance.recordEntry(source);
            if (visitor != null) performance.recordVisitor(source, visitor);
            return;
        }
        String operation = req.getMethod() + " " + req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (!consent || !WRITES.contains(operation) || ("POST".equals(req.getMethod()) && res.getStatus() != 201)) return;
        var auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth != null && auth.getPrincipal() instanceof AccountOidcUser user) {
            performance.recordActivity(user.getAccountId());
        }
    }

    private boolean excluded(HttpServletRequest req, Channel source) {
        var campaigns = req.getParameterValues("utm_source");
        var referrer = channel("/", null, req.getHeader("Referer"), req.getServerName());
        boolean blocked = "1".equals(req.getParameter("no_analytics"))
                || (campaigns != null && Arrays.stream(campaigns).anyMatch(v -> "blackmango".equalsIgnoreCase(v.strip())))
                || referrer == Channel.BLACKMANGO;
        if (blocked) {
            var session = req.getSession();
            ServicePerformance.cancelVisit(session);
            // Preserve only the expiry. Do not label the account or issue a visitor cookie.
            session.setAttribute(EXCLUDED_UNTIL, clock.millis() + ServicePerformance.WINDOW_MILLIS);
            return true;
        }
        var session = req.getSession(false);
        if (session == null || !(session.getAttribute(EXCLUDED_UNTIL) instanceof Long until)) return false;
        if (clock.millis() < until && (source == Channel.DIRECT
                || (source == Channel.INVITE && referrer == Channel.DIRECT && campaigns == null))) return true;
        session.removeAttribute(EXCLUDED_UNTIL);
        return false;
    }

    private static UUID visitorId(HttpServletRequest req, HttpServletResponse res) {
        var cookies = req.getCookies();
        if (cookies != null) {
            for (Cookie cookie : cookies) {
                if (!"sr_visitor".equals(cookie.getName())) continue;
                try {
                    UUID id = UUID.fromString(cookie.getValue());
                    if (id.toString().equals(cookie.getValue()) && id.version() == 4) return id;
                } catch (IllegalArgumentException ignored) { /* replace malformed values */ }
            }
        }
        var id = UUID.randomUUID();
        setVisitorCookie(res, id.toString(), 30 * 86400);
        return id;
    }

    private static void setVisitorCookie(HttpServletResponse res, String value, int seconds) {
        var cookie = new Cookie("sr_visitor", value);
        cookie.setPath("/");
        cookie.setMaxAge(seconds);
        cookie.setHttpOnly(true);
        cookie.setSecure(true);
        cookie.setAttribute("SameSite", "Lax");
        res.addCookie(cookie);
    }

    static Channel channel(String path, String campaign, String referrer, String ownHost) {
        if (path.equals("/invite")) return Channel.INVITE;
        if (campaign != null && campaign.length() <= 32) {
            String key = campaign.toUpperCase(Locale.ROOT);
            if ("CHATGPT.COM".equals(key)) return Channel.CHATGPT;
            for (var channel : Channel.values()) if (channel.name().equals(key)) return channel;
        }
        if (referrer == null) return Channel.DIRECT;
        try {
            var uri = URI.create(referrer);
            if ("android-app".equals(uri.getScheme())) return Channel.ANDROID;
            if (uri.getHost() == null) return Channel.DIRECT;
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            if (host.equalsIgnoreCase(ownHost)) return Channel.DIRECT;
            if (host.endsWith(".")) host = host.substring(0,host.length()-1);
            if (domain(host,"mangomarket.ai.kr")) return Channel.BLACKMANGO;
            if (domain(host,"gemini.google.com")) return Channel.GEMINI;
            if (domain(host,"google.com","google.co.kr")) return Channel.GOOGLE;
            if (domain(host,"naver.com")) return Channel.NAVER;
            if (domain(host,"bing.com")) return Channel.BING;
            if (domain(host,"chatgpt.com","chat.openai.com")) return Channel.CHATGPT;
            if (domain(host,"perplexity.ai")) return Channel.PERPLEXITY;
            if (domain(host,"claude.ai")) return Channel.CLAUDE;
            if (domain(host,"copilot.microsoft.com")) return Channel.COPILOT;
            if (domain(host,"github.com")) return Channel.GITHUB;
            if (domain(host,"discord.com","discord.gg","discordapp.com")) return Channel.DISCORD;
            if (domain(host,"kakao.com","instagram.com","facebook.com","x.com","t.co","threads.com")) return Channel.SOCIAL;
            return Channel.OTHER;
        } catch (IllegalArgumentException ignored) {
            return Channel.DIRECT;
        }
    }

    private static boolean domain(String host, String... roots) {
        for (String root : roots) if (host.equals(root) || host.endsWith("." + root)) return true;
        return false;
    }
}
