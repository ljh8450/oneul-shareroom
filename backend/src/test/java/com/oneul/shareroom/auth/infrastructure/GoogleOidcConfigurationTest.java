package com.oneul.shareroom.auth.infrastructure;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;

import static org.assertj.core.api.Assertions.assertThat;

class GoogleOidcConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(GoogleOidcConfiguration.class);

    @Test
    void usesTheViteOriginForTheGoogleCallback() {
        context.withPropertyValues("google.client.id=test-client", "google.client.secret=test-secret")
                .run(application -> {
                    var google = application.getBean(ClientRegistrationRepository.class)
                            .findByRegistrationId("google");
                    assertThat(google.getRedirectUri())
                            .isEqualTo("http://localhost:5173/login/oauth2/code/google");
                    assertThat(google.getScopes()).containsExactlyInAnyOrder("openid", "profile");
                });
    }

    @Test
    void startsWithoutAGoogleRegistrationWhenCredentialsAreAbsent() {
        context.run(application -> assertThat(application)
                .doesNotHaveBean(ClientRegistrationRepository.class));
    }

    @Test
    void usesTheConfiguredHttpsOriginAndRequestsEmailInThePilot() {
        context.withUserConfiguration(PilotAccounts.class)
                .withPropertyValues("spring.profiles.active=pilot", "google.client.id=test-client",
                        "google.client.secret=test-secret", "SHAREROOM_PILOT_ALLOWED_EMAILS=owner@example.org",
                        "SHAREROOM_PUBLIC_ORIGIN=https://pilot.example.org")
                .run(application -> {
                    var google = application.getBean(ClientRegistrationRepository.class)
                            .findByRegistrationId("google");
                    assertThat(google.getRedirectUri())
                            .isEqualTo("https://pilot.example.org/login/oauth2/code/google");
                    assertThat(google.getScopes()).containsExactlyInAnyOrder("openid", "profile", "email");
                });
    }
}
