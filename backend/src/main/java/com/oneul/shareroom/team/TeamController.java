package com.oneul.shareroom.team;

import java.io.IOException;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;
import static com.oneul.shareroom.team.TeamFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.team.TeamFailure.Reason.VALIDATION_FAILED;

@RestController
@RequestMapping("/api")
class TeamController {
    private static final Logger LOG = LoggerFactory.getLogger(TeamController.class);
    private static final Pattern UUID_FORMAT = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    private static final Pattern INVITE_TOKEN = Pattern.compile("[A-Za-z0-9_-]{32,256}");

    private final TeamService teams;
    private final ApiSecurityErrors errors;
    private final URI publicOrigin;

    TeamController(TeamService teams, ApiSecurityErrors errors,
            @Value("${SHAREROOM_PUBLIC_ORIGIN:http://localhost:5173}") URI publicOrigin) {
        this.teams = teams;
        this.errors = errors;
        this.publicOrigin = publicOrigin;
    }

    @GetMapping("/teams")
    ResponseEntity<TeamList> list(@AuthenticationPrincipal AccountOidcUser user) {
        return response(HttpStatus.OK).body(new TeamList(teams.list(accountId(user))));
    }

    @PostMapping("/teams")
    ResponseEntity<TeamService.Team> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String requestKey, @RequestBody JsonNode body) {
        String name = textField(body, "name").strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 80
                || name.codePoints().anyMatch(codePoint -> codePoint == 0
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        var result = teams.create(accountId(user), parseUuid(requestKey), name);
        return response(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.team());
    }

    @GetMapping("/teams/{teamId}")
    ResponseEntity<TeamService.TeamDetail> detail(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId) {
        return response(HttpStatus.OK).body(teams.detail(parseUuid(teamId), accountId(user)));
    }

    @PostMapping("/teams/{teamId}/invitations")
    ResponseEntity<InviteLink> issueInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId) {
        var issued = teams.issueInvitation(parseUuid(teamId), accountId(user));
        URI url = publicOrigin.resolve("/invite#token=" + issued.token());
        return response(HttpStatus.CREATED).body(new InviteLink(issued.id(), url, issued.expiresAt()));
    }

    @DeleteMapping("/teams/{teamId}/invitations/{invitationId}")
    ResponseEntity<Void> revokeInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String invitationId) {
        teams.revokeInvitation(parseUuid(teamId), parseUuid(invitationId), accountId(user));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @PostMapping("/invitations/accept")
    ResponseEntity<TeamService.Team> acceptInvitation(@AuthenticationPrincipal AccountOidcUser user,
            @RequestBody InvitationRequest request) {
        String token = textField(request.body, "token");
        if (!INVITE_TOKEN.matcher(token).matches()) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        return response(HttpStatus.OK).body(teams.acceptInvitation(token, accountId(user)));
    }

    @DeleteMapping("/teams/{teamId}/members/{membershipId}")
    ResponseEntity<Void> revokeMembership(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String membershipId) {
        teams.revokeMembership(parseUuid(teamId), parseUuid(membershipId), accountId(user));
        return response(HttpStatus.NO_CONTENT).build();
    }

    @ExceptionHandler(TeamFailure.class)
    void teamFailure(TeamFailure failure, HttpServletResponse response) throws IOException {
        var reason = failure.reason;
        errors.write(response, reason.status, reason.name(), reason.message);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    void badInput(HttpServletResponse response) throws IOException {
        teamFailure(new TeamFailure(VALIDATION_FAILED), response);
    }

    @ExceptionHandler(DataAccessException.class)
    void storageFailure(DataAccessException failure, HttpServletResponse response) throws IOException {
        LOG.error("Team storage operation failed ({})", failure.getClass().getSimpleName());
        errors.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "SERVER_ERROR", "잠시 후 다시 시도해 주세요.");
    }

    private static UUID accountId(AccountOidcUser user) {
        if (user == null) {
            throw new TeamFailure(AUTH_REQUIRED);
        }
        return user.getAccountId();
    }

    private static UUID parseUuid(String value) {
        if (!UUID_FORMAT.matcher(value).matches()) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        return UUID.fromString(value);
    }

    private static String textField(JsonNode body, String name) {
        if (body == null || !body.isObject() || body.size() != 1 || !body.path(name).isString()) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        return body.get(name).asString();
    }

    private static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
    }

    private record TeamList(List<TeamService.Team> items) {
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
