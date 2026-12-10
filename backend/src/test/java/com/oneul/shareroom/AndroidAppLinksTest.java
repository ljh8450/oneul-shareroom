package com.oneul.shareroom;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AndroidAppLinksTest {
    private static final String PATH = "/.well-known/assetlinks.json";

    private MockMvc appLinks(String fingerprint) {
        return MockMvcBuilders.standaloneSetup(new AndroidAppLinks(fingerprint)).build();
    }

    @Test
    void delegatesLinksAndMessagingToTheConfiguredSigningCertificate() throws Exception {
        String fingerprint = "ab:".repeat(31) + "cd";
        appLinks(fingerprint).perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(1)))
                .andExpect(jsonPath("$[0].relation", contains("delegate_permission/common.handle_all_urls",
                        "delegate_permission/common.use_as_origin")))
                .andExpect(jsonPath("$[0].target.namespace").value("android_app"))
                .andExpect(jsonPath("$[0].target.package_name").value("com.oneul.shareroom.mobile"))
                .andExpect(jsonPath("$[0].target.sha256_cert_fingerprints", contains("AB:".repeat(31) + "CD")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "AB:CD", "*"})
    void publishesNoDelegationWithoutAValidFingerprint(String fingerprint) throws Exception {
        appLinks(fingerprint).perform(get(PATH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$", hasSize(0)));
    }
}
