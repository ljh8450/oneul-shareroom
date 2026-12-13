package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.AiPipeline;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AiProviderTest {
    static AiPipeline pipeline(OpenAiClient api) {
        return new AiPipeline(
                new OpenAiDraftGenerator(api), new OpenAiTranscriber(api));
    }

    @Test
    void personalDeadlineRequiresAnOriginalQuoteWithAClockTime() {
        var json = new ObjectMapper();
        String due = "2026-12-12T16:00:00+09:00";
        var item = json.createObjectNode().put("dueAt", due).put("deadlineTimeQuote", "책갈피 세 장");
        AiPipeline.verifyDeadline(item, "책갈피 세 장을 준비한다", null, List.of());
        assertThat(item.hasNonNull("dueAt")).isFalse();

        String explicit = "12월 12일 오후 네 시까지";
        item.put("dueAt", due).put("deadlineTimeQuote", explicit);
        AiPipeline.verifyDeadline(item, "책갈피 세 장을 준비한다", null, List.of());
        assertThat(item.hasNonNull("dueAt")).isFalse();

        item.put("dueAt", due).put("deadlineTimeQuote", explicit);
        AiPipeline.verifyDeadline(item, "", explicit + " 책갈피 준비", List.of());
        assertThat(item.path("dueAt").asString()).isEqualTo(due);
        assertThat(item.has("deadlineTimeQuote")).isFalse();
    }

    @Test
    void withdrawalDuringTranscriptionStopsTheNextExternalTransfer() throws Exception {
        var allowed = new AtomicBoolean(true);
        var summaries = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/audio/transcriptions", exchange -> {
            exchange.getRequestBody().readAllBytes();
            allowed.set(false);
            byte[] response = "{\"text\":\"이 내용은 요약으로 전달하지 않습니다\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var stream = exchange.getResponseBody()) { stream.write(response); }
        });
        server.createContext("/chat/completions", exchange -> {
            summaries.incrementAndGet(); exchange.sendResponseHeaders(500, -1); exchange.close();
        });
        server.start();
        try {
            var json = new ObjectMapper();
            var adapter = new OpenAiClient(json, "http://127.0.0.1:" + server.getAddress().getPort(), "fixture", "fixture", "whisper-1");
            var original = json.createObjectNode().put("audio", "data:audio/webm;base64,AQID");
            assertThatThrownBy(() -> AiProviderTest.pipeline(adapter).generateTracked("MEETING_TRANSCRIPT", original, List.of(), (operation, model) -> {
                if (!allowed.get()) throw new IllegalStateException("withdrawn");
                return (ok, usage) -> {};
            })).isInstanceOf(IllegalStateException.class).hasMessage("withdrawn");
            assertThat(summaries).hasValue(0);
        } finally {
            server.stop(0);
        }
    }
}
