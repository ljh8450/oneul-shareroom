package com.oneul.shareroom.ai.infrastructure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class AiSecret {
    private AiSecret() {}

    static String load(String file, String legacyKey) {
        if (file.isBlank()) return legacyKey;
        // An explicit file must never fall back to credentials for another project.
        try {
            Path path = Path.of(file);
            if (!path.isAbsolute() || !Files.isRegularFile(path)) return "";
            try (var input = Files.newInputStream(path)) {
                byte[] bytes = input.readNBytes(4097);
                if (bytes.length > 4096) return "";
                String key = new String(bytes, StandardCharsets.US_ASCII).strip();
                return key.matches("[!-~]+") ? key : "";
            }
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return "";
        }
    }
}
