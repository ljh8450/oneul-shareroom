package com.oneul.shareroom.ai.infrastructure;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

class AiSecretTest {
    @TempDir Path directory;

    @Test
    void invalidFileNeverUsesLegacyAccount() throws Exception {
        Path file = directory.resolve("key");
        assertThat(AiSecret.load("", "legacy")).isEqualTo("legacy");
        assertThat(AiSecret.load(file.toString(), "legacy")).isEmpty();
        for (String data : List.of("", "   ", "a\nb", "a".repeat(4097))) {
            Files.writeString(file, data);
            assertThat(AiSecret.load(file.toString(), "legacy")).isEmpty();
        }
        var json = new ObjectMapper();
        var provider = new OpenAiClient(json, "http://localhost", "legacy", "text", "speech", file.toString());
        assertThatThrownBy(() -> AiProviderTest.pipeline(provider).generateTracked("PERSONAL_PLAN", json.createObjectNode(),
                List.of(), (op, model) -> fail("unconfigured request")))
                .hasMessage("PROVIDER_UNCONFIGURED");
    }

    @Test
    void fileAppliesToBothOperationsAndDenialsAreSanitized() throws Exception {
        Path file = Files.writeString(directory.resolve("key"), "test-sentinel\n");
        var count = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                if ("Bearer test-sentinel".equals(request.getRequestHeaders().getFirst("Authorization")))
                    count.incrementAndGet();
                int status = request.getRequestURI().getPath().startsWith("/audio") ? 403 : 401;
                byte[] error = "revoked test-sentinel".getBytes(java.nio.charset.StandardCharsets.UTF_8);
                request.sendResponseHeaders(status, error.length);
                request.getResponseBody().write(error);
            }
        });
        server.start();
        try {
            var json = new ObjectMapper();
            var provider = new OpenAiClient(json, "http://127.0.0.1:" + server.getAddress().getPort(),
                    "legacy", "text", "speech", file.toString());
            for (String kind : List.of("PERSONAL_PLAN", "PERSONAL_AUDIO")) {
                var input = json.createObjectNode().put("text", "sample");
                if (kind.equals("PERSONAL_AUDIO")) input.put("audio", "data:audio/webm;base64,AQID");
                assertThatThrownBy(() -> AiProviderTest.pipeline(provider).generateTracked(kind, input, List.of(), (op, model) -> (ok, usage) -> {}))
                        .hasMessage("PROVIDER_UNCONFIGURED").hasNoCause();
            }
            assertThat(count).hasValue(2);
        } finally { server.stop(0); }
    }
}
