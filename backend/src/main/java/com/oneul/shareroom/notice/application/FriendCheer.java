package com.oneul.shareroom.notice.application;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Stable inbox scopes. The friendship itself is reserved for chat and invitation cards. */
public enum FriendCheer {
    CHEER, CONGRATS;

    // One latest notification per friendship and phrase. Keep the namespace stable across releases.
    public UUID scope(UUID friendship) {
        return UUID.nameUUIDFromBytes(("friend-cheer/" + name() + "/" + friendship)
                .getBytes(StandardCharsets.UTF_8));
    }

    public static FriendCheer fromScope(UUID friendship, UUID scope) {
        if (friendship == null || friendship.equals(scope)) return null;
        for (FriendCheer phrase : values()) {
            if (phrase.scope(friendship).equals(scope)) return phrase;
        }
        return null;
    }
}
