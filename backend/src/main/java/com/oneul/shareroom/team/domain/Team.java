package com.oneul.shareroom.team.domain;

import java.util.UUID;

public record Team(UUID id, String name, Role role) {
    public enum Role { LEADER, MEMBER }
    public record Invitee(UUID id, String displayName, String note, boolean member) {}
    public record Member(UUID membershipId, UUID accountId, String displayName, Role role, @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String positionLabel) {}
}
