package com.oneul.shareroom.ai.application;

import com.oneul.shareroom.ai.infrastructure.AiCallUsage;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;

/** Run the real lease, transfer ledger and checkpoints, replacing only the two external services. */
public final class SyntheticAiDispatch {
    private SyntheticAiDispatch() {}

    public static void once(AiJobs jobs, AiCallUsage usage, JdbcTemplate db, ObjectMapper json,
            String expectedAudio, boolean failGeneration) {
        AudioTranscriber speech = (audio, meter) -> {
            if (!expectedAudio.equals(audio)) throw new AssertionError("Unexpected synthetic audio");
            meter.begin("TRANSCRIPTION", "mock-speech").accept(true, new AiMeter.Usage(null, null, 1.0));
            return new AudioTranscriber.Transcript("합성 전사", json.createArrayNode());
        };
        DraftGenerator draft = (kind, context, files, meter) -> {
            meter.begin("GENERATION", "mock-draft").accept(!failGeneration, new AiMeter.Usage(20L, 10L, null));
            if (failGeneration) throw new IllegalStateException("Synthetic provider rejection");
            var result = json.createObjectNode();
            result.putArray("items").addObject().put("resource", "TASK").put("title", "합성 할 일");
            return result;
        };
        new AiWorker(jobs, new AiPipeline(draft, speech), db, usage).process();
    }
}
