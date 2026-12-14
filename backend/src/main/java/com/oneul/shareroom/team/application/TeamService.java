package com.oneul.shareroom.team.application;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.WriteRequests;
import com.oneul.shareroom.push.application.MeetingReminders;
import com.oneul.shareroom.team.domain.Team;
import com.oneul.shareroom.team.domain.Team.Member;
import com.oneul.shareroom.team.domain.Team.Role;
import com.oneul.shareroom.team.infrastructure.TeamRepository;
import com.oneul.shareroom.team.infrastructure.TeamRepository.ActiveMembership;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVITE_UNAVAILABLE;
import static com.oneul.shareroom.api.ApiFailure.Reason.INVITE_USED;
import static com.oneul.shareroom.api.ApiFailure.Reason.LEADER_REQUIRED;
import static com.oneul.shareroom.api.ApiFailure.Reason.NOT_FOUND;
import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiFailure.Reason.VERSION_CONFLICT;
import static com.oneul.shareroom.api.ApiRequest.sha256;

@Service
public class TeamService {
    private static final String CREATE_TEAM = "createTeam";
    private static final String TRANSFER_LEADER = "transferTeamLeader";
    private static final Duration INVITE_LIFETIME = Duration.ofHours(24);
    private final TeamRepository repository;
    private final Clock clock;
    private final WriteRequests writes;
    private final MeetingReminders reminders;
    private final SecureRandom random = new SecureRandom();

    TeamService(TeamRepository repository, Clock clock, WriteRequests writes, MeetingReminders reminders) {
        this.repository = repository;
        this.clock = clock;
        this.writes = writes;
        this.reminders = reminders;
    }

    @Transactional(readOnly = true)
    public List<Team> list(UUID actor) {
        return repository.list(actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public CreatedTeam create(UUID actor, UUID requestKey, String name) {
        UUID teamId = UUID.randomUUID();
        var previous = writes.claimSingle(actor, CREATE_TEAM, requestKey, "/api/teams\n" + name, teamId);
        if (previous.isPresent()) {
            return new CreatedTeam(requireActiveMembership(previous.get(), actor).team(), false);
        }

        repository.createWithLeader(teamId, name, actor);
        return new CreatedTeam(new Team(teamId, name, Role.LEADER), true);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public TeamDetail detail(UUID teamId, UUID actor) {
        Team team = requireActiveMembership(teamId, actor).team();
        var members = repository.members(teamId);
        UUID activeInvitation = null;
        if (team.role() == Role.LEADER) {
            activeInvitation = repository.activeInvitation(teamId, now());
        }
        return new TeamDetail(team, members, activeInvitation);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void changePosition(UUID teamId, UUID actor, UUID memberId, String position) {
        lockForLeader(teamId, actor);
        repository.changePosition(teamId, memberId, position);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Team changeName(UUID teamId, UUID actor, String name) {
        repository.lockTeam(teamId);
        Team current = requireLeader(teamId, actor).team();
        if (!current.name().equals(name)) {
            repository.rename(teamId, name);
            repository.recordNameChange(teamId, actor, current.name(), name, now());
        }
        return new Team(teamId, name, current.role());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamDetail transferLeader(UUID teamId, UUID actor, UUID requestKey, UUID targetId) {
        repository.lockTeam(teamId);
        var current = requireActiveMembership(teamId, actor);
        String request = "/api/teams/" + teamId + "/leadership/transfer\n" + targetId;
        // The previous leader can recover the result of a committed request while still a member.
        if (writes.claimSingle(actor, TRANSFER_LEADER, requestKey, request, targetId).isPresent()) {
            return detail(teamId, actor);
        }
        checkLeader(current);
        if (current.id().equals(targetId)) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        boolean eligible = repository.canBecomeLeader(teamId, targetId);
        if (!eligible) {
            throw new ApiFailure(VERSION_CONFLICT, "위임할 수 있는 멤버가 바뀌었어요. 최신 팀 정보를 확인해 주세요.");
        }

        repository.transferRole(current.id(), targetId);
        repository.recordTransfer(teamId, actor, targetId, now());
        return detail(teamId, actor);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public IssuedInvitation issueInvitation(UUID teamId, UUID actor) {
        lockForLeader(teamId, actor);
        Instant now = now();
        repository.revokeOutstandingInvitations(teamId, now);
        byte[] secret = new byte[32];
        random.nextBytes(secret);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        UUID id = UUID.randomUUID();
        Instant expiresAt = now.plus(INVITE_LIFETIME);
        repository.insertInvitation(id, teamId, actor, sha256(token), expiresAt);
        return new IssuedInvitation(id, token, expiresAt);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeInvitation(UUID teamId, UUID invitationId, UUID actor) {
        lockForLeader(teamId, actor);
        var invitation = repository.lockInvitation(teamId, invitationId);
        if (invitation.acceptedBy() != null) {
            throw new ApiFailure(INVITE_USED);
        }
        if (!invitation.revoked()) {
            repository.revokeInvitation(invitationId, now());
        }
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public Team acceptInvitation(String token, UUID actor) {
        var target = repository.invitationTarget(sha256(token));
        repository.lockTeam(target.teamId());
        var invitation = repository.lockInvitation(target.teamId(), target.id());
        Optional<Team> current = repository.findActiveMembership(target.teamId(), actor).map(ActiveMembership::team);
        if (invitation.acceptedBy() != null) {
            if (!actor.equals(invitation.acceptedBy())) {
                throw new ApiFailure(INVITE_USED);
            }
            return current.orElseThrow(() -> new ApiFailure(INVITE_USED));
        }
        Instant now = now();
        if (invitation.revoked() || !invitation.expiresAt().isAfter(now)) {
            throw new ApiFailure(INVITE_UNAVAILABLE);
        }
        if (current.isPresent()) {
            return current.get();
        }

        repository.activateMembership(target.teamId(), actor, now);
        repository.accept(target.id(), actor, now);
        return requireActiveMembership(target.teamId(), actor).team();
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void revokeMembership(UUID teamId, UUID membershipId, UUID actor) {
        repository.lockTeam(teamId);
        var current = requireActiveMembership(teamId, actor);
        if (current.team().role() != Role.LEADER && !current.id().equals(membershipId)) {
            throw new ApiFailure(FORBIDDEN);
        }

        boolean activeLeader = repository.isActiveLeader(teamId, membershipId);
        if (activeLeader) {
            throw new ApiFailure(LEADER_REQUIRED);
        }

        Instant now = now();
        var revoked = repository.revokeMembership(teamId, membershipId, now);
        if (revoked.isPresent()) {
            reminders.revokeForMembership(membershipId, revoked.orElseThrow(), now);
            repository.revokeShares(teamId, membershipId, now);
        }
    }

    public UUID requireMember(UUID teamId, UUID actor) {
        return requireActiveMembership(teamId, actor).id();
    }

    public boolean isLeader(UUID teamId, UUID actor) {
        return requireActiveMembership(teamId, actor).team().role() == Role.LEADER;
    }

    public UUID lockForMember(UUID teamId, UUID actor) {
        repository.lockTeam(teamId);
        return requireActiveMembership(teamId, actor).id();
    }

    public void lockForLeader(UUID teamId, UUID actor) {
        repository.lockTeam(teamId);
        requireLeader(teamId, actor);
    }

    private ActiveMembership requireLeader(UUID teamId, UUID actor) {
        var membership = requireActiveMembership(teamId, actor);
        checkLeader(membership);
        return membership;
    }

    private static void checkLeader(ActiveMembership membership) {
        if (membership.team().role() != Role.LEADER) {
            throw new ApiFailure(FORBIDDEN);
        }
    }

    private ActiveMembership requireActiveMembership(UUID teamId, UUID actor) {
        return repository.findActiveMembership(teamId, actor).orElseThrow(() -> new ApiFailure(NOT_FOUND));
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    public record TeamDetail(Team team, List<Member> members, UUID activeInvitationId) {
    }

    public record CreatedTeam(Team team, boolean created) {
    }

    public record IssuedInvitation(UUID id, String token, Instant expiresAt) {
        @Override
        public String toString() {
            return "IssuedInvitation[id=" + id + ", expiresAt=" + expiresAt + "]";
        }
    }

}
