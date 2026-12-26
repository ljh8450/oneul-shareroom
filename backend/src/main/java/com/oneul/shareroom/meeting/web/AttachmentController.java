package com.oneul.shareroom.meeting.web;

import java.util.Map;
import java.util.UUID;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.api.FileDelivery;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.FileAssets;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.AttachmentUpload.Target;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.domain.FileTrash;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.enumValue;
import static com.oneul.shareroom.api.ApiRequest.optionalUuid;
import static com.oneul.shareroom.api.ApiRequest.parseTimestamp;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.noContent;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.privateResponse;

@RestController
@RequestMapping("/api/files")
class AttachmentController {
    private final FileAssets files;
    private final FileBodyCache bodies;

    AttachmentController(FileAssets files, FileBodyCache bodies) {
        this.files = files;
        this.bodies = bodies;
    }

    @GetMapping
    ResponseEntity<?> catalog(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam Map<String, String> params, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        var target = target(params);
        if (target.task()) return privateResponse(HttpStatus.OK, files.forTask(accountId(user), target,
                optionalUuid(cursor), CatalogPage.limit(limit)));
        if (target.teamId() != null) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return privateResponse(HttpStatus.OK, files.list(accountId(user), target.meetingId(),
                optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @GetMapping("/trash")
    ResponseEntity<FileTrash> trash(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam Map<String, String> params, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, files.trash(accountId(user), target(params),
                optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PostMapping("/{fileId}/restore")
    ResponseEntity<Void> restore(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String fileId, @RequestParam String revokedAt) {
        files.restore(parseUuid(fileId), accountId(user), parseTimestamp(revokedAt));
        return noContent();
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<AttachmentUpload.Info> upload(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file, @RequestParam String scope,
            @RequestParam Map<String, String> params, @RequestParam String kind,
            @RequestParam(defaultValue = "false") boolean reusePrivate) {
        var actor = accountId(user);
        return saved(actor, files.upload(actor, parseUuid(key), input(file, scope, params, kind), reusePrivate));
    }

    @PostMapping(path = "/{fileId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<AttachmentUpload.Info> replace(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file, @RequestParam String scope,
            @RequestParam Map<String, String> params, @RequestParam String kind) {
        var actor = accountId(user);
        return saved(actor, files.replace(actor, parseUuid(fileId), parseUuid(key), input(file, scope, params, kind)));
    }

    @GetMapping("/{fileId}/content")
    ResponseEntity<byte[]> content(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId,
            @RequestParam(defaultValue = "false") boolean preview,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String previous) {
        var actor = accountId(user);
        var id = parseUuid(fileId);
        return bodies.read(FileBodyCache.Source.ASSET, id, actor, preview, previous,
                cached -> files.content(id, actor, cached));
    }

    @DeleteMapping("/{fileId}")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId) {
        files.revoke(parseUuid(fileId), accountId(user));
        return noContent();
    }

    private static ResponseEntity<AttachmentUpload.Info> saved(UUID actor, FileAssets.Written result) {
        var file = result.value();
        var response = ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
        if (OfficeDocument.supports(file.contentType())) {
            response.header("X-File-ETag", FileDelivery.originalTag(actor, file.id()));
        }
        return response.body(file);
    }

    private static Target target(Map<String, String> params) {
        return new Target(optionalUuid(params.get("teamId")), optionalUuid(params.get("meetingId")),
                optionalUuid(params.get("preparationId")), optionalUuid(params.get("goalId")));
    }

    private static AttachmentUpload input(MultipartFile file, String scope, Map<String, String> params, String kind) {
        return UploadInput.read(file, enumValue(AttachmentUpload.Scope.class, scope), target(params),
                enumValue(AttachmentUpload.Kind.class, kind));
    }
}
