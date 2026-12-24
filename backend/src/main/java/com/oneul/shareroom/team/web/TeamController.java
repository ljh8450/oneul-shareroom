package com.oneul.shareroom.team.web;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.oneul.shareroom.team.application.TeamService;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.team.domain.Team;
import com.oneul.shareroom.team.domain.Team.Invitee;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class TeamController {
    private static final Pattern INVITE_TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,256}");

    private final TeamService teams;
    private final URI publicOrigin;

    TeamController(TeamService teams,
            @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") URI publicOrigin) {
        this.teams = teams;
        this.publicOrigin = publicOrigin;
    }

    @GetMapping("/teams")
    ResponseEntity<TeamList> list(@AuthenticationPrincipal AccountOidcUser user) {
        return response(HttpStatus.OK).body(new TeamList(teams.list(accountId(user))));
    }

    @PostMapping("/teams")
    ResponseEntity<Team> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String requestKey, @RequestBody JsonNode body) {
        String name = requiredText(textField(body, "name"), 80);
        var result = teams.create(accountId(user), parseUuid(requestKey), name);
        return response(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.team());
    }

    @GetMapping("/teams/{teamId}")
    ResponseEntity<TeamService.TeamDetail> detail(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId) {
        return response(HttpStatus.OK).body(teams.detail(parseUuid(teamId), accountId(user)));
    }

    @PatchMapping("/teams/{teamId}")
    ResponseEntity<Team> changeName(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestBody JsonNode body) {
        String name = requiredText(textField(body, "name"), 80);
        return response(HttpStatus.OK).body(teams.changeName(parseUuid(teamId), accountId(user), name));
    }

    @PostMapping("/teams/{teamId}/leadership/transfer")
    ResponseEntity<TeamService.TeamDetail> transferLeader(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestHeader("Idempotency-Key") String requestKey, @RequestBody JsonNode body) {
        UUID targetId = parseUuid(textField(body, "membershipId"));
        return response(HttpStatus.OK).body(teams.transferLeader(parseUuid(teamId), accountId(user),
                parseUuid(requestKey), targetId));
    }

    @PostMapping("/teams/{teamId}/invitations")
    ResponseEntity<InviteLink> issueInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestBody(required = false) JsonNode body) {
        if (body != null) requireObjectSize(body, 1);
        UUID replacing = body == null || body.path("replacing").isNull() ? null
                : parseUuid(stringValue(body.path("replacing")));
        var issued = teams.issueInvitation(parseUuid(teamId), accountId(user), body == null, replacing);
        URI url = publicOrigin.resolve("/invite#token=" + issued.token());
        return response(HttpStatus.CREATED).body(new InviteLink(issued.id(), url, issued.expiresAt()));
    }

    @GetMapping("/teams/{teamId}/invitees")
    ResponseEntity<Invitees> invitees(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId) {
        UUID actor = accountId(user);
        return response(HttpStatus.OK).body(new Invitees(actor, teams.invitees(parseUuid(teamId), actor)));
    }

    private record Invitees(UUID viewer, List<Invitee> items) {}

    @PostMapping("/teams/{teamId}/friend-invitations")
    ResponseEntity<Void> inviteFriend(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 2);
        JsonNode replacing = body.path("replacing");
        teams.inviteFriend(parseUuid(teamId), accountId(user), parseUuid(stringValue(body.path("friendshipId"))),
                replacing.isNull() ? null : parseUuid(stringValue(replacing)), parseUuid(key));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @PostMapping("/invitations/{invitationId}/accept")
    ResponseEntity<Team> acceptFriendInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String invitationId) {
        return response(HttpStatus.OK).body(teams.acceptFriendInvitation(parseUuid(invitationId), accountId(user)));
    }

    @DeleteMapping("/teams/{teamId}/invitations/{invitationId}")
    ResponseEntity<Void> revokeInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String invitationId) {
        teams.revokeInvitation(parseUuid(teamId), parseUuid(invitationId), accountId(user));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @PostMapping("/invitations/accept")
    ResponseEntity<Team> acceptInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @RequestBody InvitationRequest request) {
        String token = textField(request.body, "token");
        if (!INVITE_TOKEN.matcher(token).matches()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return response(HttpStatus.OK).body(teams.acceptInvitation(token, accountId(user)));
    }

    @PatchMapping("/teams/{teamId}/members/{membershipId}")
    ResponseEntity<Void> changePosition(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String membershipId, @RequestBody JsonNode body) {
        com.oneul.shareroom.api.ApiRequest.requireObjectSize(body, 1);
        String position = body.path("positionLabel").isNull() ? "" : textField(body, "positionLabel").strip();
        teams.changePosition(parseUuid(teamId), accountId(user), parseUuid(membershipId),
                position.isEmpty() ? null : requiredText(position, 24));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @DeleteMapping("/teams/{teamId}/members/{membershipId}")
    ResponseEntity<Void> revokeMembership(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String membershipId) {
        teams.revokeMembership(parseUuid(teamId), parseUuid(membershipId), accountId(user));
        return response(HttpStatus.NO_CONTENT).build();
    }

    private static String textField(JsonNode body, String name) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path(name).isString()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return body.get(name).asString();
    }

    private static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
    }

    private record TeamList(List<Team> items) {
    }

    private record InviteLink(UUID id, URI inviteUrl, Instant expiresAt) {
        @Override
        public String toString() {
            return "InviteLink[id=" + id + ", expiresAt=" + expiresAt + "]";
        }
    }

    private static final class InvitationRequest {
        private final JsonNode body;

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        InvitationRequest(JsonNode body) {
            this.body = body;
        }
    }
}
