package com.oneul.shareroom.team;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.MissingRequestHeaderException;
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
@RequestMapping("/api/teams")
class TeamController {
    private static final Logger LOG = LoggerFactory.getLogger(TeamController.class);
    private static final Pattern UUID_FORMAT = Pattern.compile("(?i)[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");

    private final TeamService teams;
    private final ApiSecurityErrors errors;

    TeamController(TeamService teams, ApiSecurityErrors errors) {
        this.teams = teams;
        this.errors = errors;
    }

    @GetMapping
    ResponseEntity<TeamList> list(@AuthenticationPrincipal AccountOidcUser user) {
        return response(HttpStatus.OK).body(new TeamList(teams.list(accountId(user))));
    }

    @PostMapping
    ResponseEntity<TeamService.Team> create(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String requestKey, @RequestBody JsonNode body) {
        var nameField = body.get("name");
        if (!body.isObject() || body.size() != 1 || nameField == null || !nameField.isString()) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        String name = nameField.asString().strip();
        if (name.isEmpty() || name.codePointCount(0, name.length()) > 80
                || name.codePoints().anyMatch(codePoint -> codePoint == 0
                        || (codePoint >= Character.MIN_SURROGATE && codePoint <= Character.MAX_SURROGATE))) {
            throw new TeamFailure(VALIDATION_FAILED);
        }
        var result = teams.create(accountId(user), parseUuid(requestKey), name);
        return response(result.created() ? HttpStatus.CREATED : HttpStatus.OK).body(result.team());
    }

    @GetMapping("/{teamId}")
    ResponseEntity<TeamService.TeamDetail> detail(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId) {
        return response(HttpStatus.OK).body(teams.detail(parseUuid(teamId), accountId(user)));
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

    private static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
    }

    private record TeamList(List<TeamService.Team> items) {
    }
}
