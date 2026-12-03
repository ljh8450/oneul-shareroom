package com.oneul.shareroom.auth;

import java.util.Arrays;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;

@Component
@Profile("pilot")
class PilotAccounts {
    private final Set<String> emails;

    PilotAccounts(@Value("${SHAREROOM_PILOT_ALLOWED_EMAILS:}") String configuredEmails) {
        emails = Arrays.stream(configuredEmails.split(","))
                .map(PilotAccounts::normalize)
                .filter(email -> !email.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
        Assert.isTrue(!emails.isEmpty(), "SHAREROOM_PILOT_ALLOWED_EMAILS must contain at least one email");
    }

    boolean allows(Object principal) {
        if (!(principal instanceof OidcUser user)) {
            return false;
        }
        var token = user.getIdToken();
        var email = token.getEmail();
        return Boolean.TRUE.equals(token.getEmailVerified()) && email != null && emails.contains(normalize(email));
    }

    private static String normalize(String email) {
        return email.strip().toLowerCase(Locale.ROOT);
    }
}
