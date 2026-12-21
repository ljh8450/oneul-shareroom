package com.oneul.shareroom.ai.application;

import java.util.function.BiConsumer;

@FunctionalInterface
public interface AiMeter {
    record Usage(Long inputTokens, Long outputTokens, Double audioSeconds) {}

    /** No reliable response. Never retain provider text, nested exceptions or request details. */
    final class UnknownTransfer extends RuntimeException {
        public UnknownTransfer() { super("PROVIDER_UNKNOWN"); }
    }

    /** Invoke immediately before each transfer. A denial must abort the request.
     * Complete once on a confirmed response or rejection. On UnknownTransfer leave
     * the attempt open so it cannot be counted as a confirmed failure or refunded. */
    BiConsumer<Boolean, Usage> begin(String operation, String model);
}
