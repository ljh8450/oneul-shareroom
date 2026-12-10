package com.oneul.shareroom.team.domain;

import java.util.UUID;

public record Team(UUID id, String name, Role role) {
    public enum Role { LEADER, MEMBER }
    public record Member(UUID membershipId, UUID accountId, String displayName, Role role) {}
}
