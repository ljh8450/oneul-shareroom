package com.oneul.shareroom;

import java.io.ByteArrayInputStream;
import java.util.zip.GZIPInputStream;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
        var zipped = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "br, gzip, deflate"))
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
    void ordinaryResourcesAndErrorsRetainTheDefaultPolicy() throws Exception {
        for (String path : new String[]{"/index.html", "/assets/unversioned.js", "/assets/missing-12345678.js"}) {
            var response = mvc.perform(get(path).header(HttpHeaders.ACCEPT_ENCODING, "gzip"))
                    .andExpect(path.contains("missing") ? status().isNotFound() : status().isOk()).andReturn().getResponse();
            assertThat(response.getHeader(HttpHeaders.CONTENT_ENCODING)).isNull();
            assertThat(response.getHeader(HttpHeaders.CACHE_CONTROL)).isNull();
        }
    }
}
