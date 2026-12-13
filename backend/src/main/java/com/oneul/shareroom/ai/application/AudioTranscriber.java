package com.oneul.shareroom.ai.application;

import tools.jackson.databind.JsonNode;

public interface AudioTranscriber {
    record Transcript(String text, JsonNode segments) {}

    Transcript transcribe(String audio, AiMeter meter);
}
