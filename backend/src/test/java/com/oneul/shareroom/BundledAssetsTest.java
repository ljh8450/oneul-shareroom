package com.oneul.shareroom;

import java.io.ByteArrayInputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.servlet.config.annotation.ResourceHandlerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringJUnitWebConfig(BundledAssetsTest.Web.class)
class BundledAssetsTest {
    @TestConfiguration(proxyBeanMethods = false)
    @EnableWebMvc
    @Import(BundledAssets.class)
    static class Web implements WebMvcConfigurer {
        @Override public void addResourceHandlers(ResourceHandlerRegistry registry) {
            registry.addResourceHandler("/**").addResourceLocations("classpath:/static/");
        }
    }

    private MockMvc mvc;

    @BeforeEach
    void setUp(@Autowired WebApplicationContext context) {
        mvc = MockMvcBuilders.webAppContextSetup(context).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/assets/index-Qw7F9_aZ.js", "/assets/TodayPage-bbFg4-A3.css"})
    void negotiatesGzipAndCachesOnlyTheRequestedVariant(String path) throws Exception {
        var zipped = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "gzip, deflate"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(zipped.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(zipped.getHeader(HttpHeaders.CACHE_CONTROL)).contains("private", "max-age=31536000", "immutable");
        assertThat(zipped.getHeaders(HttpHeaders.VARY)).contains(HttpHeaders.ACCEPT_ENCODING);

        var original = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "gzip;q=0, identity"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(original.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
        assertThat(original.getHeader(HttpHeaders.CACHE_CONTROL)).contains("private", "immutable");
        assertThat(original.getHeaders(HttpHeaders.VARY)).contains(HttpHeaders.ACCEPT_ENCODING);
        assertThat(zipped.getContentType()).isEqualTo(original.getContentType());
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(zipped.getContentAsByteArray()))) {
            assertThat(stream.readAllBytes()).isEqualTo(original.getContentAsByteArray());
        }
    }

    @Test
    void offersPrivateBrotliOnlyForSupportedRequests(@TempDir Path root) throws Exception {
        String name = "index-Qw7F9_aZ.js";
        String path = "/assets/" + name;
        var original = mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse();
        // Node zlib Brotli bytes for this test resource with CRLF or LF checkouts.
        byte[] br = Base64.getDecoder().decode(original.getContentAsByteArray().length == 45
                ? "CxaAZXhwb3J0IGNvbnN0IGV4YW1wbGUgPSAncmVuZGVyIGFzc2V0IHRlc3QnOw0KAw=="
                : "ixWAZXhwb3J0IGNvbnN0IGV4YW1wbGUgPSAncmVuZGVyIGFzc2V0IHRlc3QnOwoD");
        Files.write(Files.createDirectory(root.resolve("oneul-br")).resolve(name + ".br"), br);
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        try (var resources = new URLClassLoader(new URL[] {root.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(resources);
            for (String accepted : new String[]{"gzip, br", "BR;Q=0.9, gzip;q=0.4", "gzip;q=0, *;q=1"}) {
                var response = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, accepted))
                        .andExpect(status().isOk()).andReturn().getResponse();
                assertThat(response.getContentAsByteArray()).isEqualTo(br);
                assertThat(response.getContentType()).isEqualTo(original.getContentType());
                assertThat(response.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("br");
                assertThat(response.getHeaders(HttpHeaders.VARY)).contains(HttpHeaders.ACCEPT_ENCODING);
                assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).contains("private", "immutable", "max-age=31536000");
            }
            for (String accepted : new String[]{"br;q=0, gzip", "br;q=0.2, gzip;q=0.8", "br;q=2, gzip"}) {
                var response = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, accepted))
                        .andExpect(status().isOk()).andReturn().getResponse();
                assertThat(response.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
            }
            var plain = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "br", "br;q=0, gzip;q=0, *"))
                    .andExpect(status().isOk()).andReturn().getResponse();
            assertThat(plain.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
            assertThat(plain.getContentAsByteArray()).isEqualTo(original.getContentAsByteArray());
            var partial = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "br, gzip")
                            .header(HttpHeaders.RANGE, "bytes=0-5"))
                    .andExpect(status().isPartialContent()).andReturn().getResponse();
            assertThat(partial.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
            assertThat(partial.getContentAsString()).isEqualTo("export");
            mvc.perform(get(path + ".br")).andExpect(status().isNotFound());
            mvc.perform(get("/oneul-br/" + name + ".br")).andExpect(status().isNotFound());
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @Test
    void respectsPreferencesAndExplicitRefusalsWhenBrotliIsMissing() throws Exception {
        String path = "/assets/TodayPage-bbFg4-A3.css";
        var fallback = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "br, gzip, deflate"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(fallback.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        var plain = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "identity, gzip;q=0.5"))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(plain.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
        mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "br, *;q=0")).andExpect(status().isNotAcceptable());
    }

    @Test
    void reusableEntryArtworkIsShortLivedAndPrivate() throws Exception {
        var logo = mvc.perform(get("/icons/wordmark.svg")).andExpect(status().isOk())
                .andReturn().getResponse();
        assertThat(logo.getContentAsString()).contains("<svg");
        assertThat(logo.getHeader(HttpHeaders.CACHE_CONTROL)).contains("private", "max-age=900")
                .doesNotContain("immutable");
    }

    @Test
    @org.springframework.test.annotation.DirtiesContext
    void memberAndGuestDocumentsCannotShareCompressedBytes(@TempDir Path root) throws Exception {
        var dir = Files.createDirectory(root.resolve("oneul-br"));
        Files.writeString(dir.resolve("index.html.br"), "guest");
        Files.writeString(dir.resolve("member.html.br"), "member");
        var thread = Thread.currentThread();
        var previous = thread.getContextClassLoader();
        try (var resources = new URLClassLoader(new URL[]{root.toUri().toURL()}, previous)) {
            thread.setContextClassLoader(resources);
            for (boolean member : new boolean[]{true, false, true, false}) {
                var request = get("/index.html").header(HttpHeaders.ACCEPT_ENCODING, "br");
                if (member) request.requestAttr(BrowserRoutes.MEMBER_HOME, true);
                else request.header(BrowserRoutes.MEMBER_HOME, "true");
                var result = mvc.perform(request).andExpect(status().isOk()).andReturn().getResponse();
                assertThat(result.getContentAsString()).isEqualTo(member ? "member" : "guest");
                assertThat(result.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("br");
                var headers = new HttpHeaders();
                headers.addAll(HttpHeaders.VARY, result.getHeaders(HttpHeaders.VARY));
                assertThat(headers.getVary()).contains(HttpHeaders.COOKIE, HttpHeaders.AUTHORIZATION,
                        "DNT", "Sec-GPC", "Sec-Fetch-Mode", "Sec-Fetch-Dest");
            }
        } finally {
            thread.setContextClassLoader(previous);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/index.html", "/demo.html", "/demo-app.html"})
    void compressesDocumentsWithoutGivingThemImmutableCaching(String path) throws Exception {
        var zipped = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "gzip"))
                .andExpect(status().isOk()).andReturn().getResponse();
        var original = mvc.perform(get(path)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(zipped.getHeader(HttpHeaders.CONTENT_ENCODING)).isEqualTo("gzip");
        assertThat(zipped.getContentType()).startsWith("text/html");
        var headers = new HttpHeaders();
        headers.addAll(HttpHeaders.VARY, zipped.getHeaders(HttpHeaders.VARY));
        var vary = headers.getVary();
        assertThat(vary).contains(HttpHeaders.ACCEPT_ENCODING);
        if (path.equals("/index.html")) {
            assertThat(vary).contains(HttpHeaders.COOKIE, HttpHeaders.AUTHORIZATION);
            assertThat(zipped.getHeader(HttpHeaders.CACHE_CONTROL)).isNull();
        } else {
            assertThat(zipped.getHeader(HttpHeaders.CACHE_CONTROL))
                    .contains("private", "max-age=60", "must-revalidate").doesNotContain("immutable");
        }
        try (var stream = new GZIPInputStream(new ByteArrayInputStream(zipped.getContentAsByteArray()))) {
            assertThat(stream.readAllBytes()).isEqualTo(original.getContentAsByteArray());
        }
    }

    @Test
    void ordinaryResourcesAndErrorsRetainTheDefaultPolicy() throws Exception {
        for (String path : new String[]{"/assets/unversioned.js", "/assets/missing-12345678.js"}) {
            var response = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "gzip"))
                    .andExpect(path.contains("missing") ? status().isNotFound() : status().isOk()).andReturn().getResponse();
            assertThat(response.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
            assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isNull();
        }
    }
}
