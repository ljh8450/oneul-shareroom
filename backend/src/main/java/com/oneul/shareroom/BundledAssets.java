package com.oneul.shareroom;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.HttpResource;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;

@Configuration(proxyBeanMethods = false)
class BundledAssets implements WebMvcConfigurer {
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        registry.addResourceHandler("/camera-v1/*")
                .addResourceLocations("classpath:/static/camera-v1/")
                .setCacheControl(CacheControl.maxAge(Duration.ofDays(30)).cachePrivate());
        // These public images have stable names, so keep the browser lifetime short.
        registry.addResourceHandler("/icons/{file:(?:wordmark|app-icon)\\.svg}")
                .addResourceLocations("classpath:/static/icons/")
                .setCacheControl(CacheControl.maxAge(Duration.ofMinutes(15)).cachePrivate());
        // These documents are compressed at build time. Only the two static
        // demos set a cache lifetime here. BrowserRoutes handles anonymous home visits.
        registry.addResourceHandler("/{file:(?:demo|demo-app|index)\\.html}")
                .addResourceLocations("classpath:/static/")
                .resourceChain(false).addResolver(new BundleResolver());
        // Only Vite's content-addressed scripts and styles receive immutable caching.
        registry.addResourceHandler("/assets/{file:[A-Za-z0-9_-]+-[A-Za-z0-9_-]{8}\\.(?:js|css)}")
                .addResourceLocations("classpath:/static/assets/")
                .resourceChain(false).addResolver(new BundleResolver());
    }

    private static class BundleResolver extends PathResourceResolver {
        private static final Pattern QUALITY = Pattern.compile("(?i)q\\s*=\\s*(0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)");
        // Only resolved classpath files can enter these maps, never raw request paths.
        private final Map<String, Asset> gzip = new ConcurrentHashMap<>();
        private final Map<String, Asset> brotli = new ConcurrentHashMap<>();

        @Override
        protected Resource resolveResourceInternal(HttpServletRequest request, String path,
                List<? extends Resource> locations, ResourceResolverChain chain) {
            Resource file = super.resolveResourceInternal(request, path, locations, chain);
            if (file == null || request == null) return file;
            var q = qualities(request);
            double any = q.getOrDefault("*", 0.0);
            // Identity is the fallback unless expressly refused (including *;q=0).
            double plain = q.getOrDefault("identity", q.getOrDefault("*", 1.0) == 0 ? 0.0 : -1.0);
            if (request.getHeader(HttpHeaders.RANGE) == null) {
                String name = file.getFilename();
                double br = q.getOrDefault("br", any);
                double gz = q.getOrDefault("gzip", any);
                if (br > 0 && br >= gz && br >= plain) {
                    // Keep the two compressed representations separate even on
                    // concurrent guest and signed-in requests to the same URL.
                    boolean member = "index.html".equals(name)
                            && Boolean.TRUE.equals(request.getAttribute(BrowserRoutes.MEMBER_HOME));
                    var encoded = brotli.computeIfAbsent(member ? "member.html" : name, key -> {
                        var privateFile = new ClassPathResource("oneul-br/" + key + ".br");
                        if (member && !privateFile.exists()) privateFile = new ClassPathResource("oneul-br/index.html.br");
                        return privateFile.exists() ? new Asset(file, privateFile, "br") : null;
                    });
                    if (encoded != null) return encoded;
                }
                if (gz > 0 && gz >= plain)
                    return gzip.computeIfAbsent(name, key -> new Asset(file, file, "gzip"));
            }
            if (plain == 0) throw new ResponseStatusException(HttpStatus.NOT_ACCEPTABLE);
            return new Asset(file, file, null);
        }

        private static Map<String, Double> qualities(HttpServletRequest request) {
            Map<String, Double> q = new HashMap<>();
            var lines = request.getHeaders(HttpHeaders.ACCEPT_ENCODING);
            while (lines.hasMoreElements()) {
                for (String item : lines.nextElement().split(",")) {
                    String[] parts = item.split(";", 2);
                    String coding = parts[0].trim().toLowerCase(Locale.ROOT);
                    double weight = 1;
                    if (parts.length == 2) {
                        var match = QUALITY.matcher(parts[1].trim());
                        weight = match.matches() ? Double.parseDouble(match.group(1)) : 0;
                    }
                    // An explicit refusal must survive repeated field lines and wildcard preferences.
                    q.merge(coding, weight, Math::min);
                }
            }
            return q;
        }
    }

    private static class Asset extends ByteArrayResource implements HttpResource {
        private final Resource file;
        private final String encoding;

        Asset(Resource file, Resource content, String encoding) {
            super(bytes(content, "gzip".equals(encoding)));
            this.file = file;
            this.encoding = encoding;
        }

        private static byte[] bytes(Resource file, boolean compressed) {
            try {
                if (!compressed) return file.getContentAsByteArray();
                var buffer = new ByteArrayOutputStream();
                try (var gzip = new GZIPOutputStream(buffer); var input = file.getInputStream()) {
                    input.transferTo(gzip);
                }
                return buffer.toByteArray();
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }

        @Override public String getFilename() { return file.getFilename(); }
        @Override public long lastModified() throws IOException { return file.lastModified(); }

        @Override
        public HttpHeaders getResponseHeaders() {
            var headers = new HttpHeaders();
            headers.setVary(List.of(HttpHeaders.ACCEPT_ENCODING));
            switch (getFilename()) {
                // The forwarded resource writes the final Vary header, including
                // the navigation and privacy inputs checked by BrowserRoutes.
                case "index.html" -> headers.setVary(List.of(
                        HttpHeaders.ACCEPT_ENCODING, HttpHeaders.COOKIE, HttpHeaders.AUTHORIZATION,
                        "DNT", "Sec-GPC", "Sec-Fetch-Mode", "Sec-Fetch-Dest"));
                case "demo.html", "demo-app.html" -> headers.setCacheControl(
                        CacheControl.maxAge(Duration.ofMinutes(1)).cachePrivate().mustRevalidate());
                default -> headers.setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable());
            }
            if (encoding != null) headers.set(HttpHeaders.CONTENT_ENCODING, encoding);
            return headers;
        }
    }
}
