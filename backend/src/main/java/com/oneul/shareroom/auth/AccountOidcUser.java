package com.oneul.shareroom.auth;

import java.io.Serial;
import java.util.UUID;

import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;

public final class AccountOidcUser extends DefaultOidcUser {
    @Serial
    private static final long serialVersionUID = 1L;

    private final UUID accountId;

    public AccountOidcUser(UUID accountId, OidcUser verifiedUser) {
        super(verifiedUser.getAuthorities(), verifiedUser.getIdToken(), verifiedUser.getUserInfo());
        this.accountId = accountId;
    }

    public UUID getAccountId() {
        return accountId;
    }

    @Override
    public String getName() {
        return accountId.toString();
    }
}
