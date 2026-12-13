package com.oneul.shareroom.ai.application;

import java.util.function.BiConsumer;

@FunctionalInterface
public interface AiMeter {
    record Usage(Long inputTokens, Long outputTokens, Double audioSeconds) {}

    /** Invoke immediately before each transfer. A denial must abort the request.
     * Complete once with transport success and available usage, including on failure. */
    BiConsumer<Boolean, Usage> begin(String operation, String model);
}
