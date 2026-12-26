package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.domain.AiValues;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.regex.Pattern;

@Component
public record AiPipeline(DraftGenerator generator, AudioTranscriber transcriber) {
    private static final Pattern CLOCK_TIME = Pattern.compile(
            "(?iu)(?:\\d{1,2}:\\d{2}|\\d{1,2}\\s*(?:시(?!간)|[ap]\\.?m\\.?\\b)|"
                    + "(?:열두|열한|여덟|아홉|일곱|여섯|다섯|네|세|두|한|열)\\s*시(?!간)|"
                    + "자정|정오|\\b(?:noon|midnight)\\b)");

    public JsonNode generateTracked(String kind, JsonNode original, List<Map<String, Object>> sources, AiMeter meter) {
        return generateTracked(kind, original, sources, meter,
                tools.jackson.databind.node.JsonNodeFactory.instance.nullNode(), ignored -> {});
    }

    JsonNode generateTracked(String kind, JsonNode original, List<Map<String, Object>> sources,
            AiMeter meter, JsonNode saved, Consumer<AudioTranscriber.Transcript> checkpoint) {
        String text = AiValues.field(original, "correctedTranscript", 12000);
        JsonNode segments = null;
        if ((text == null || text.isBlank()) && original.hasNonNull("audio")) {
            var speech = saved.hasNonNull("text")
                    ? new AudioTranscriber.Transcript(AiValues.field(saved, "text", 12000), saved.get("segments"))
                    : transcriber.transcribe(original.get("audio").asString(), meter);
            text = speech.text();
            segments = speech.segments();
            if (text == null || text.isBlank()) throw new IllegalStateException("EMPTY_TRANSCRIPT");
            if (text.codePointCount(0, text.length()) > 12000) throw new IllegalStateException("TRANSCRIPT_TOO_LONG");
            com.oneul.shareroom.api.ApiRequest.boundedText(text, 12000);
            if (!saved.hasNonNull("text")) checkpoint.accept(speech);
        }
        ObjectNode context = tools.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        for (String field : List.of("text", "area", "target", "minutesVersion", "date", "sketchTarget", "image",
                "fieldAssist", "editInstruction", "editKind"))
            if (original.hasNonNull(field)) context.set(field, original.get(field).deepCopy());
        if (text != null) context.put("transcript", text);
        var result = generator.generate(kind, context, sources, meter);
        if (!result.path("items").isArray() || result.path("items").size() > 30)
            throw new IllegalStateException("INVALID_RESULT");
        for (var item : result.path("items")) {
            if (!(item instanceof ObjectNode proposal)) throw new IllegalStateException("INVALID_RESULT");
            if ("PERSONAL_PLAN".equals(kind) || "PERSONAL_AUDIO".equals(kind))
                verifyDeadline(proposal, original.path("text").asString(""), text, sources);
        }
        if ("PERSONAL_AUDIO".equals(kind) && text != null && !original.hasNonNull("target")
                && result.path("items").size() == 1 && CLOCK_TIME.matcher(text).find()) {
            var task = (ObjectNode) result.path("items").path(0);
            if ("TASK".equals(task.path("resource").asString()) && !task.hasNonNull("dueAt")
                    && !CLOCK_TIME.matcher(task.path("note").asString("")).find()) {
                var flags = task.withArray("needsConfirmation");
                if (flags.valueStream().noneMatch(flag -> "TIME".equals(flag.asString()))) flags.add("TIME");
            }
        }
        result.remove("transcriptText");
        result.remove("segments");
        if (text != null) result.put("transcriptText", text);
        if (segments != null && segments.isArray()) result.set("segments", segments);
        return result;
    }

    public static void verifyDeadline(ObjectNode item, String memo, String transcript, List<Map<String, Object>> sources) {
        String quote = item.path("deadlineTimeQuote").asString("");
        item.remove("deadlineTimeQuote");
        if (!item.hasNonNull("dueAt")) return;
        if (!DeadlineEvidence.supports(item, quote, memo, transcript, sources)) {
            item.putNull("dueAt");
            item.remove("evidence");
            if (!item.path("needsConfirmation").isArray()) item.putArray("needsConfirmation");
            var flags = item.withArray("needsConfirmation");
            if (flags.valueStream().noneMatch(v -> "TIME".equals(v.asString("")))) flags.add("TIME");
        }
    }
}
