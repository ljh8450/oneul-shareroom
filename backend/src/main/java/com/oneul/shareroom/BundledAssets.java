package com.oneul.shareroom;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.GZIPOutputStream;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.resource.HttpResource;
import org.springframework.web.servlet.resource.PathResourceResolver;
import org.springframework.web.servlet.resource.ResourceResolverChain;

@Configuration(proxyBeanMethods = false)
class BundledAssets implements WebMvcConfigurer {
    @Override
    public void addResourceHandlers(ResourceHandlerRegistry registry) {
        // Only Vite's content-addressed scripts and styles. Keep HTML, workers and private APIs unchanged.
        registry.addResourceHandler("/assets/{file:[A-Za-z0-9_-]+-[A-Za-z0-9_-]{8}\\.(?:js|css)}")
                .addResourceLocations("classpath:/static/assets/")
                .resourceChain(false).addResolver(new BundleResolver());
    }

    private static class BundleResolver extends PathResourceResolver {
        // Only resolved classpath files can enter this map. Compress once per file and process.
        private final Map<String, Asset> gzip = new ConcurrentHashMap<>();

        @Override
        protected Resource resolveResourceInternal(HttpServletRequest request, String path,
                List<? extends Resource> locations, ResourceResolverChain chain) {
            Resource file = super.resolveResourceInternal(request, path, locations, chain);
            if (file == null || request == null || request.getHeader(HttpHeaders.RANGE) != null) return file;
            String accepted = request.getHeader(HttpHeaders.ACCEPT_ENCODING);
            // Use the unweighted gzip token advertised by browsers. Declined encodings stay uncompressed.
            if (accepted != null && Arrays.stream(accepted.split(",")).anyMatch(s -> s.trim().equalsIgnoreCase("gzip"))) {
                return gzip.computeIfAbsent(file.getFilename(), name -> new Asset(file, true));
            }
            return new Asset(file, false);
        }
    }

    private static class Asset extends ByteArrayResource implements HttpResource {
        private final Resource file;
        private final boolean compressed;

        Asset(Resource file, boolean compressed) {
            super(bytes(file, compressed));
            this.file = file;
            this.compressed = compressed;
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
            headers.setCacheControl(CacheControl.maxAge(Duration.ofDays(365)).cachePrivate().immutable());
            headers.setVary(List.of(HttpHeaders.ACCEPT_ENCODING));
            if (compressed) headers.set(HttpHeaders.CONTENT_ENCODING, "gzip");
            return headers;
        }
    }
}
