package com.oneul.shareroom.api;

import java.util.UUID;
import java.util.regex.Pattern;

import com.oneul.shareroom.auth.AccountOidcUser;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

public final class ApiRequest {
    private static final Pattern UUID_FORMAT = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private ApiRequest() {
    }

    public static UUID accountId(AccountOidcUser user) {
        if (user == null) {
            throw new ApiFailure(AUTH_REQUIRED);
        }
        return user.getAccountId();
    }

    public static UUID parseUuid(String value) {
        if (!UUID_FORMAT.matcher(value).matches()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return UUID.fromString(value);
    }

    public static String requiredText(String value, int maxLength) {
        String text = value.strip();
        if (text.isEmpty() || text.codePointCount(0, text.length()) > maxLength
                || text.codePoints().anyMatch(codePoint -> codePoint == 0
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return text;
    }
}
