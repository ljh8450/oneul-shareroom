package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

class AiPipelineTest {
    private final ObjectMapper json = new ObjectMapper();
    private final AiMeter meter = (operation, model) -> (success, usage) -> {};

    @Test
    void replaceEitherStageAndKeepTranscriptProvenance() {
        var original = json.createObjectNode().put("audio", "private");
        var calls = new AtomicInteger();
        AudioTranscriber speech = (audio, observer) -> {
            calls.incrementAndGet();
            return new AudioTranscriber.Transcript("전사", json.createArrayNode().add("구간"));
        };
        DraftGenerator generator = (kind, context, sources, observer) -> {
            assertThat(context.has("audio")).isFalse();
            var output = json.createObjectNode().put("transcriptText", "가짜").put("segments", "가짜");
            output.putArray("items").addObject().put("title", context.path("transcript").asString());
            return output;
        };
        var pipeline = new AiPipeline(generator, speech);
        var result = pipeline.generateTracked("PERSONAL_AUDIO", original, List.of(), meter);
        assertThat(result.path("transcriptText").asString()).isEqualTo("전사");
        assertThat(result.at("/segments/0").asString()).isEqualTo("구간");
        assertThat(original.path("audio").asString()).isEqualTo("private");
        original.put("correctedTranscript", "직접 수정");
        result = pipeline.generateTracked("PERSONAL_AUDIO", original, List.of(), meter);
        assertThat(result.at("/items/0/title").asString()).isEqualTo("직접 수정");
        assertThat(result.has("segments")).isFalse();
        assertThat(calls).hasValue(1);
        var invalid = new AiPipeline((k, c, s, m) -> json.createObjectNode(), speech);
        assertThatThrownBy(() -> invalid.generateTracked("PERSONAL_AUDIO", original, List.of(), meter))
                .hasMessage("INVALID_RESULT");
    }

    @Test
    void rejectsRateLimitServerErrorMalformedJsonAndInvalidItems() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/chat/completions", request -> {
            try (request) {
                request.getRequestBody().readAllBytes();
                int index = calls.getAndIncrement();
                String content = index == 2 ? "{" : "{\"items\":{}}";
                byte[] body = json.writeValueAsBytes(Map.of("choices", List.of(Map.of("message", Map.of("content", content)))));
                request.getResponseHeaders().set("Content-Type", "application/json");
                request.sendResponseHeaders(index == 0 ? 429 : index == 1 ? 500 : 200, body.length);
                request.getResponseBody().write(body);
            }
        });
        server.start();
        try {
            var api = new OpenAiClient(json, "http://127.0.0.1:" + server.getAddress().getPort(), "test", "text", "audio");
            var pipeline = new AiPipeline(new OpenAiDraftGenerator(api), (data, m) -> fail("unexpected audio"));
            for (String expected : List.of("429", "500", "JacksonException", "INVALID_RESULT")) {
                var error = catchThrowable(() -> pipeline.generateTracked("PERSONAL_PLAN",
                        json.createObjectNode().put("text", "할 일"), List.of(), meter));
                if (expected.equals("JacksonException"))
                    assertThat(error).isInstanceOf(tools.jackson.core.JacksonException.class);
                else assertThat(error).hasMessageContaining(expected);
            }
            assertThat(calls).hasValue(4);
        } finally {
            server.stop(0);
        }
    }
}
