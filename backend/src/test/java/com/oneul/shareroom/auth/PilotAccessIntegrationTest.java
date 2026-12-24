package com.oneul.shareroom.auth;

import com.oneul.shareroom.account.application.AccountService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@Testcontainers
@org.springframework.test.annotation.DirtiesContext
@ActiveProfiles("pilot")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "google.client.id=false", "spring.flyway.enabled=true", "SHAREROOM_PUBLIC_ORIGIN=https://pilot.example.org",
        "SHAREROOM_PILOT_ALLOWED_EMAILS=pilot-member@example.org"})
@Import(OidcSessionIntegrationTest.ProviderConfiguration.class)
class PilotAccessIntegrationTest extends PilotSignInSupport {
    @MockitoSpyBean AccountService accounts;

    @Test
    void allowsAParticipantAndKeepsOperatorEndpointsPrivate() throws Exception {
        assertThat(get("/actuator/health", null).statusCode()).isEqualTo(200);
        assertThat(get("/actuator/env", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/operator/tickets", null).statusCode()).isEqualTo(401);

        var permitted = signIn("pilot-member");
        assertThat(location(permitted)).isEqualTo("/");
        var cookie = sessionCookie(permitted).split(";", 2)[0];
        clearInvocations(accounts);
        assertThat(get("/api/me", cookie).statusCode()).isEqualTo(200);
        verify(accounts).profile(any());
        verify(accounts, never()).isActive(any());
        clearInvocations(accounts);
        assertThat(get("/api/friends/entry", cookie).statusCode()).isEqualTo(200);
        verify(accounts).friendEntry(any());
        verify(accounts, never()).isActive(any());
        assertThat(get("/api/today", cookie).statusCode()).isEqualTo(200);
        verify(accounts).isActive(any());
        assertThat(get("/actuator/health/db", cookie).statusCode()).isEqualTo(403);
        assertThat(get("/api/operator/tickets", cookie).statusCode()).isEqualTo(403);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM spring_session WHERE principal_name IS NOT NULL",
                Integer.class)).isEqualTo(1);

        var denied = signIn("pilot-outsider");
        assertThat(location(denied)).isEqualTo("/?login=failed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM accounts", Integer.class)).isEqualTo(1);
        clearInvocations(accounts);
        assertThat(get("/api/friends/entry", null).statusCode()).isEqualTo(401);
        verify(accounts, never()).friendEntry(any());

        jdbc.update("""
                INSERT INTO account_deletion_ledger (account_id, identity_hash, request_id, deleted_at)
                SELECT id, account_identity_hash(oidc_issuer, oidc_subject), gen_random_uuid(), now() FROM accounts
                """);
        assertThat(get("/api/friends/entry", cookie).statusCode()).isEqualTo(401);
        assertThat(get("/api/me", cookie).statusCode()).isEqualTo(401);
    }

}
