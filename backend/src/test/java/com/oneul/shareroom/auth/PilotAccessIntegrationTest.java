package com.oneul.shareroom.auth;


import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles("pilot")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "google.client.id=false", "spring.flyway.enabled=true", "SHAREROOM_PUBLIC_ORIGIN=https://pilot.example.org",
        "SHAREROOM_PILOT_ALLOWED_EMAILS=pilot-member@example.org"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class PilotAccessIntegrationTest extends PilotSignInSupport {
    @Test
    void allowsAParticipantAndKeepsOperatorEndpointsPrivate() throws Exception {
        assertThat(get("/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/env", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/operator/tickets", null).statusCode()).isEqualTo(401);

        var permitted = signIn("pilot-member");
        assertThat(location(permitted)).isEqualTo("/");
        var cookie = sessionCookie(permitted).split(";", 2)[0];
        assertThat(get("/api/me", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/api/today", cookie).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/health/db", cookie).statusCode()).isEqualTo(403);
        assertThat(get("/api/operator/tickets", cookie).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name IS NOT NULL",
                Integer.class)).isEqualTo(1);

        var denied = signIn("pilot-outsider");
        assertThat(location(denied)).isEqualTo("/?login=failed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isEqualTo(1);
    }

}
