package com.oneul.shareroom.meeting.web;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.FileAssets;
import com.oneul.shareroom.meeting.application.TeamHistory;
import com.oneul.shareroom.meeting.application.TeamTemplates;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.expectedVersion;
import static com.oneul.shareroom.api.ApiRequest.optionalUuid;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/teams/{teamId}")
public class TeamCatalogController {
    private final TeamTemplates templates;
    private final TeamHistory history;
    private final FileAssets files;

    TeamCatalogController(TeamTemplates templates, TeamHistory history, FileAssets files) {
        this.templates = templates;
        this.history = history;
        this.files = files;
    }

    @GetMapping("/templates")
    ResponseEntity<CatalogPage<TeamTemplates.Document>> catalog(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK,
                templates.list(parseUuid(teamId), accountId(user), optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PostMapping("/templates")
    ResponseEntity<TeamTemplates.Document> create(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 3);
        var request = new TeamTemplates.Create(title(body), enumValue(TeamTemplates.Kind.class, stringValue(body.path("kind"))),
                requiredText(stringValue(body.path("body")), 4000));
        var result = templates.create(parseUuid(teamId), accountId(user), parseUuid(key), request);
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    @GetMapping("/templates/{templateId}/versions")
    ResponseEntity<CatalogPage<TeamTemplates.Version>> versions(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String templateId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        Integer before = cursor == null ? null : CatalogPage.positiveInteger(cursor);
        return privateResponse(HttpStatus.OK, templates.versions(parseUuid(teamId), parseUuid(templateId), accountId(user),
                before, CatalogPage.limit(limit)));
    }

    @GetMapping("/templates/{templateId}/versions/{versionId}")
    ResponseEntity<TeamTemplates.Version> original(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String templateId, @PathVariable String versionId) {
        return privateResponse(HttpStatus.OK,
                templates.original(parseUuid(teamId), parseUuid(templateId), parseUuid(versionId), accountId(user)));
    }

    @PostMapping("/templates/{templateId}/versions")
    ResponseEntity<TeamTemplates.Version> revise(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String templateId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 3);
        var request = new TeamTemplates.Revise(title(body), requiredText(stringValue(body.path("body")), 4000), expectedVersion(body));
        var result = templates.revise(parseUuid(teamId), parseUuid(templateId), accountId(user), parseUuid(key), request);
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    @DeleteMapping("/templates/{templateId}")
    ResponseEntity<Void> archive(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String templateId, @RequestParam String expectedVersion) {
        templates.archive(parseUuid(teamId), parseUuid(templateId), accountId(user), CatalogPage.positiveInteger(expectedVersion));
        return noContent();
    }

    @GetMapping("/meetings/{meetingId}/template-versions")
    ResponseEntity<CatalogPage<TeamTemplates.Selection>> selections(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, templates.selections(parseUuid(teamId), parseUuid(meetingId),
                accountId(user), optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PutMapping("/meetings/{meetingId}/template-versions/{versionId}")
    ResponseEntity<Void> select(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String versionId) {
        templates.select(parseUuid(teamId), parseUuid(meetingId), parseUuid(versionId), accountId(user));
        return noContent();
    }

    @GetMapping("/history")
    ResponseEntity<CatalogPage<TeamHistory.Hit>> history(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String q, @RequestParam(required = false) String kind,
            @RequestParam(required = false) String cursor, @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, history.search(parseUuid(teamId), accountId(user),
                q == null ? "" : requiredText(q, 100), kind == null ? null : enumValue(TeamHistory.Kind.class, kind),
                TeamHistory.Cursor.parse(cursor), CatalogPage.limit(limit)));
    }

    @GetMapping("/file-versions")
    ResponseEntity<CatalogPage<AttachmentUpload.Info>> latestFiles(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK,
                files.latestForTeam(parseUuid(teamId), accountId(user), optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PutMapping("/meetings/{meetingId}/files/{fileId}")
    ResponseEntity<Void> linkFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String fileId) {
        files.link(parseUuid(teamId), parseUuid(meetingId), parseUuid(fileId), accountId(user));
        return noContent();
    }

    private static String title(JsonNode body) {
        return requiredText(stringValue(body.path("title")), 120);
    }

    public static <T> ResponseEntity<T> privateResponse(HttpStatus status, T body) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(body);
    }

    public static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }
}
