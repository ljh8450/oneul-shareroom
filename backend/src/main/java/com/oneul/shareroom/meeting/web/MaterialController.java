package com.oneul.shareroom.meeting.web;

import java.net.URI;
import java.util.List;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.MaterialService;
import com.oneul.shareroom.meeting.domain.Material;
import com.oneul.shareroom.meeting.domain.Material.Kind;
import com.oneul.shareroom.meeting.domain.Material.MaterialWrite;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.httpsUrl;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/teams/{teamId}")
class MaterialController {
    private final MaterialService materials;

    MaterialController(MaterialService materials) {
        this.materials = materials;
    }

    @PostMapping("/meetings/{meetingId}/materials")
    ResponseEntity<Material> create(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 3);
        String title = requiredText(stringValue(body.path("title")), 120);
        String url = httpsUrl(stringValue(body.path("url")));
        Kind kind = parseKind(stringValue(body.path("kind")));
        var result = materials.create(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key),
                new MaterialWrite(title, kind, url));
        var status = result.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(result.material());
    }

    @GetMapping("/materials")
    ResponseEntity<MaterialList> list(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(new MaterialList(materials.list(parseUuid(teamId), accountId(user))));
    }

    @DeleteMapping("/materials/{materialId}")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String materialId) {
        materials.revoke(parseUuid(teamId), parseUuid(materialId), accountId(user));
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }

    @GetMapping("/materials/{materialId}/open")
    ResponseEntity<Void> open(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String materialId) {
        String url = materials.openUrl(parseUuid(teamId), parseUuid(materialId), accountId(user));
        return ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(url))
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).header("Referrer-Policy", "no-referrer").build();
    }

    private static Kind parseKind(String value) {
        try {
            return Kind.valueOf(value);
        } catch (IllegalArgumentException invalid) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
    }

    private record MaterialList(List<Material> items) {
    }
}
