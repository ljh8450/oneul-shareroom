package com.oneul.shareroom.meeting.web;

import java.nio.charset.StandardCharsets;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.FileAssets;
import com.oneul.shareroom.meeting.domain.AttachmentUpload;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import org.springframework.http.ContentDisposition;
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
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.noContent;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.privateResponse;

@RestController
@RequestMapping("/api/files")
class AttachmentController {
    private final FileAssets files;

    AttachmentController(FileAssets files) {
        this.files = files;
    }

    @GetMapping
    ResponseEntity<CatalogPage<AttachmentUpload.Info>> catalog(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, files.list(accountId(user), optionalUuid(meetingId),
                optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<AttachmentUpload.Info> upload(@AuthenticationPrincipal AccountOidcUser user,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file, @RequestParam String scope,
            @RequestParam(required = false) String meetingId, @RequestParam String kind) {
        return saved(files.upload(accountId(user), parseUuid(key), input(file, scope, meetingId, kind)));
    }

    @PostMapping(path = "/{fileId}/versions", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<AttachmentUpload.Info> replace(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file, @RequestParam String scope,
            @RequestParam(required = false) String meetingId, @RequestParam String kind) {
        return saved(files.replace(accountId(user), parseUuid(fileId), parseUuid(key), input(file, scope, meetingId, kind)));
    }

    @GetMapping("/{fileId}/content")
    ResponseEntity<byte[]> content(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId) {
        var content = files.content(parseUuid(fileId), accountId(user));
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .header("X-Content-Type-Options", "nosniff")
                .headers(headers -> headers.setContentDisposition(ContentDisposition.attachment()
                        .filename(content.name(), StandardCharsets.UTF_8).build()))
                .body(content.bytes());
    }

    @DeleteMapping("/{fileId}")
    ResponseEntity<Void> revoke(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String fileId) {
        files.revoke(parseUuid(fileId), accountId(user));
        return noContent();
    }

    private static ResponseEntity<AttachmentUpload.Info> saved(FileAssets.Written result) {
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    private static AttachmentUpload input(MultipartFile file, String scope, String meetingId, String kind) {
        return UploadInput.read(file, enumValue(AttachmentUpload.Scope.class, scope), optionalUuid(meetingId),
                enumValue(AttachmentUpload.Kind.class, kind));
    }
}
