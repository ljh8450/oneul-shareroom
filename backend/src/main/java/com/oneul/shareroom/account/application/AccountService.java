package com.oneul.shareroom.account.application;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.account.domain.Account;
import com.oneul.shareroom.account.infrastructure.AccountRepository;
import com.oneul.shareroom.account.infrastructure.SessionProfiles;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.chat.ChatService;
import com.oneul.shareroom.today.domain.PlannerDay;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiRequest.requiredText;

@Service
public class AccountService {
    private static final int DISPLAY_NAME_LIMIT = 80;
    private final AccountRepository accounts;
    private final SessionProfiles profiles;

    public AccountService(AccountRepository accounts, SessionProfiles profiles) {
        this.accounts = accounts;
        this.profiles = profiles;
    }

    public record Profile(String displayName, boolean guidePending, boolean operator, boolean aiReader,
                          boolean incidentOperator) {}

    public record VerifiedProfile(UUID viewer, Profile profile) {}
    public record VerifiedToday(UUID viewer, Profile profile, PlannerDay day) {
        public static final String HEADER = "X-Include-Today";
    }

    public Optional<Profile> profile(UUID accountId) {
        return profiles.profile(accountId);
    }

    public record FriendEntry(UUID viewer, Profile profile, List<ChatService.Friend> items) {}

    public Optional<FriendEntry> friendEntry(UUID accountId) {
        return profiles.friendEntry(accountId);
    }

    @Transactional
    public boolean claimGuide(UUID accountId) {
        return accounts.claimGuide(accountId) == 1;
    }

    public boolean isActive(UUID accountId) {
        return profiles.active(accountId);
    }

    public record LinkedAccount(UUID id, boolean created) {}

    @Transactional
    public LinkedAccount linkOidcAccount(String issuer, String subject, String fullName) {
        requireAvailableIdentity(issuer, subject);
        String displayName = fullName == null || fullName.isBlank()
                ? "공유함 멤버" : fullName.strip();
        if (displayName.codePointCount(0, displayName.length()) > DISPLAY_NAME_LIMIT) {
            displayName = displayName.substring(0, displayName.offsetByCodePoints(0, DISPLAY_NAME_LIMIT));
        }
        int inserted = accounts.insertIfAbsent(UUID.randomUUID(), issuer, subject, displayName);
        requireAvailableIdentity(issuer, subject);
        return new LinkedAccount(accounts.findByOidcIssuerAndOidcSubject(issuer, subject).orElseThrow().getId(), inserted == 1);
    }

    private void requireAvailableIdentity(String issuer, String subject) {
        if (accounts.isDeletedIdentity(issuer, subject)) throw new OAuth2AuthenticationException("account_deleted");
    }

    @Transactional
    public Profile updateDisplayName(UUID id, String value) {
        String name = requiredText(value, DISPLAY_NAME_LIMIT);
        if (accounts.updateDisplayName(id, name) == 0) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        return profile(id).orElseThrow(() -> new ApiFailure(AUTH_REQUIRED));
    }
}
