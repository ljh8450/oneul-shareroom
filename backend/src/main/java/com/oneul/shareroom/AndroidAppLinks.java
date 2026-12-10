package com.oneul.shareroom;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
class AndroidAppLinks {
    private final String fingerprint;

    AndroidAppLinks(@Value("${SHAREROOM_ANDROID_CERT_SHA256:}") String fingerprint) {
        this.fingerprint = fingerprint;
    }

    @GetMapping("/.well-known/assetlinks.json")
    Object statements() {
        if (!fingerprint.matches("(?i)([a-f0-9]{2}:){31}[a-f0-9]{2}")) return List.of();
        return List.of(
                Map.of(
                        "relation",
                        List.of("delegate_permission/common.handle_all_urls",
                                "delegate_permission/common.use_as_origin"),
                        "target",
                        Map.of(
                                "namespace",
                                "android_app",
                                "package_name",
                                "com.oneul.shareroom.mobile",
                                "sha256_cert_fingerprints",
                                List.of(fingerprint.toUpperCase(Locale.ROOT)))));
    }
}
