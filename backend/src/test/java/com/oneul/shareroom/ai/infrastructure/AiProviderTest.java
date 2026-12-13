package com.oneul.shareroom.ai.infrastructure;

import com.oneul.shareroom.ai.application.AiPipeline;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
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
    void missingSpokenTimeRequiresConfirmationInsteadOfInventingADeadline() {
        var json = new ObjectMapper();
        var pipeline = new AiPipeline((kind, context, sources, meter) -> {
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource", "TASK").putNull("note").putNull("dueAt");
            return result;
        }, (data, meter) -> { throw new AssertionError("corrected transcript must skip audio"); });
        var input = json.createObjectNode().put("correctedTranscript", "내일 오후 세 시에 독서 모임을 준비해 주세요.");
        var item = pipeline.generateTracked("PERSONAL_AUDIO", input, List.of(), (op, model) -> (ok, usage) -> {})
                .at("/items/0");
        assertThat(item.path("dueAt").isNull()).isTrue();
        assertThat(item.at("/needsConfirmation/0").asString()).isEqualTo("TIME");
    }

    @Test
    void koreanAudioUsesLanguageHintsAndMetersDurationWithoutInventingSegments() throws Exception {
        var requests = new java.util.concurrent.LinkedBlockingQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/audio/transcriptions", exchange -> {
            requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] response = """
                    {"text":"금요일이 아니라 목요일 오후 두 시","usage":{"type":"duration","seconds":5}}
                    """.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var stream = exchange.getResponseBody()) { stream.write(response); }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            for (var model : List.of("gpt-transcribe", "whisper-1")) {
                var client = new OpenAiClient(new ObjectMapper(), url, "fixture", "unused", model);
                var calls = new AtomicInteger();
                var transcript = new OpenAiTranscriber(client).transcribe("data:audio/wav;base64,AQID", (op, name) -> {
                    assertThat(op).isEqualTo("TRANSCRIPTION");
                    assertThat(name).isEqualTo(model);
                    return (ok, usage) -> {
                        assertThat(ok).isTrue();
                        assertThat(usage.audioSeconds()).isEqualTo(5.0);
                        calls.incrementAndGet();
                    };
                });
                assertThat(calls).hasValue(1);
                assertThat(transcript.text()).isEqualTo("금요일이 아니라 목요일 오후 두 시");
                assertThat(transcript.segments()).isNull();
                var body = requests.remove();
                assertThat(body).contains(model, "recording.wav");
                if ("gpt-transcribe".equals(model)) {
                    assertThat(body).contains("languages[]", "\r\nko\r\n", "정정 발화").doesNotContain("verbose_json");
                } else {
                    assertThat(body).contains("verbose_json").doesNotContain("languages[]", "prompt");
                }
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void generationPreservesStructuredOutputAndRejectsTruncatedDrafts() throws Exception {
        var json = new ObjectMapper();
        var requests = new java.util.concurrent.LinkedBlockingQueue<tools.jackson.databind.JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            var body = json.readTree(exchange.getRequestBody());
            requests.add(body);
            var choice = Map.of("finish_reason", body.has("reasoning_effort") ? "stop" : "length",
                    "message", Map.of("content", "{\"items\":[]}"));
            byte[] response = json.writeValueAsBytes(Map.of("choices", List.of(choice)));
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, response.length);
            try (var stream = exchange.getResponseBody()) { stream.write(response); }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var generator = new OpenAiDraftGenerator(new OpenAiClient(json, url, "fixture", "gpt-6-luna", "unused"));
            var input = json.createObjectNode().put("image", "data:image/png;base64,AQID");
            generator.generate("PERSONAL_PLAN", input, List.of(), (operation, model) -> {
                assertThat(operation).isEqualTo("GENERATION");
                assertThat(model).isEqualTo("gpt-6-luna");
                return (ok, usage) -> {};
            });
            var body = requests.remove();
            assertThat(body.path("model").asString()).isEqualTo("gpt-6-luna");
            assertThat(body.path("reasoning_effort").asString()).isEqualTo("none");
            assertThat(body.path("max_completion_tokens").asInt()).isEqualTo(8192);
            assertThat(body.at("/response_format/json_schema/strict").asBoolean()).isTrue();
            assertThat(body.at("/messages/1/content/0/type").asString()).isEqualTo("image_url");
            var alternate = new OpenAiDraftGenerator(new OpenAiClient(json, url, "fixture", "alternate", "unused"));
            assertThatThrownBy(() -> alternate.generate("TEAM", json.createObjectNode(), List.of(),
                    (op, model) -> (ok, usage) -> {})).hasMessage("INVALID_RESULT");
            var fallback = requests.remove();
            assertThat(fallback.has("reasoning_effort")).isFalse();
            assertThat(fallback.has("max_completion_tokens")).isFalse();
            assertThat(fallback.at("/response_format/type").asString()).isEqualTo("json_object");
        } finally {
            server.stop(0);
        }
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
