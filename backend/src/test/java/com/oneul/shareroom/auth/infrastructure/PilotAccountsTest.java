package com.oneul.shareroom.auth.infrastructure;

import java.time.Instant;
import java.util.HashMap;

import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class PilotAccountsTest {
    private final PilotAccounts accounts = new PilotAccounts(PilotAccounts.Registration.ALLOWLIST, " Owner@example.org, member@example.org ");

    @Test
    void allowsOnlyVerifiedEmailsOnThePilotList() {
        assertThat(accounts.allows(account("owner@EXAMPLE.org", true))).isTrue();
        assertThat(accounts.allows(account("member@example.org", true))).isTrue();
        assertThat(accounts.allows(account("outsider@example.org", true))).isFalse();
        assertThat(accounts.allows(account("owner@example.org", false))).isFalse();
        assertThat(accounts.allows(account("owner@example.org", null))).isFalse();
        assertThat(accounts.allows(account(null, true))).isFalse();
        assertThat(accounts.allows("anonymousUser")).isFalse();
    }

    @Test
    void rejectsAnEmptyPilotList() {
        assertThatIllegalArgumentException().isThrownBy(() -> new PilotAccounts(PilotAccounts.Registration.ALLOWLIST, " , "));
    }

    @Test
    void publicRegistrationRequiresAVerifiedNonblankAddress() {
        var open = new PilotAccounts(PilotAccounts.Registration.PUBLIC, "");
        assertThat(open.allows(account("new@example.org", true))).isTrue();
        assertThat(open.allows(account("new@example.org", false))).isFalse();
        assertThat(open.allows(account(" ", true))).isFalse();
        assertThat(open.allows("anonymousUser")).isFalse();
    }

    private DefaultOidcUser account(String email, Boolean verified) {
        var claims = new HashMap<String, Object>();
        claims.put("sub", "test-account");
        if (email != null) {
            claims.put("email", email);
        }
        if (verified != null) {
            claims.put("email_verified", verified);
        }
        var now = Instant.now();
        return new DefaultOidcUser(null, new OidcIdToken("test-token", now, now.plusSeconds(60), claims));
    }
}
