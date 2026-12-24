package com.oneul.shareroom;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

/** Buffer only bounded list responses. Never compress credentials, token endpoints or downloads. */
@Component
final class PagedJsonCompression extends OncePerRequestFilter {
    private static final Pattern PAGES = Pattern.compile(
            "/api/(?:(?:teams|friends)/[a-fA-F0-9-]{36}/chat|today/unplanned|planner/tasks)");

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"GET".equals(request.getMethod()) || request.getHeader(HttpHeaders.RANGE) != null
                || !PAGES.matcher(request.getRequestURI()).matches();
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        response.addHeader(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING);
        // Opt in only on an unambiguous, explicit browser gzip token.
        var encodings = Collections.list(request.getHeaders(HttpHeaders.ACCEPT_ENCODING)).stream()
                .flatMap(line -> Arrays.stream(line.split(","))).map(String::trim)
                .filter(item -> item.split(";", 2)[0].trim().equalsIgnoreCase("gzip")).toList();
        if (encodings.size() != 1 || !encodings.getFirst().equalsIgnoreCase("gzip")) {
            chain.doFilter(request, response);
            return;
        }

        var page = new ContentCachingResponseWrapper(response);
        chain.doFilter(request, page);
        if (response.isCommitted()) return;
        String type = page.getContentType();
        if (page.getStatus() == 200 && type != null && type.split(";", 2)[0].equalsIgnoreCase("application/json")
                && !page.containsHeader(HttpHeaders.CONTENT_ENCODING) && page.getContentSize() >= 1024) {
            var encoded = new ByteArrayOutputStream();
            try (var gzip = new GZIPOutputStream(encoded); var body = page.getContentInputStream()) {
                body.transferTo(gzip);
            }
            if (encoded.size() < page.getContentSize()) {
                response.setHeader(HttpHeaders.CONTENT_ENCODING, "gzip");
                response.setContentLength(encoded.size());
                encoded.writeTo(response.getOutputStream());
                return;
            }
        }
        page.copyBodyToResponse();
    }
}
