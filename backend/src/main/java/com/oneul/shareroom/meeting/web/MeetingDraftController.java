package com.oneul.shareroom.meeting.web;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.MeetingDrafts;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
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
import static com.oneul.shareroom.meeting.web.TeamCatalogController.privateResponse;

@RestController
@RequestMapping("/api/teams/{teamId}/meetings/{meetingId}/drafts")
class MeetingDraftController {
    private final MeetingDrafts drafts;

    MeetingDraftController(MeetingDrafts drafts) {
        this.drafts = drafts;
    }

    @GetMapping
    ResponseEntity<CatalogPage<MeetingDrafts.View>> list(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, drafts.list(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @GetMapping("/{draftId}")
    ResponseEntity<MeetingDrafts.View> get(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String draftId, @RequestParam(required = false) String view) {
        boolean sharedOnly = view != null && enumValue(MeetingDrafts.Visibility.class, view) == MeetingDrafts.Visibility.TEAM;
        return privateResponse(HttpStatus.OK, drafts.get(
                parseUuid(teamId), parseUuid(meetingId), parseUuid(draftId), accountId(user), sharedOnly));
    }

    @PostMapping
    ResponseEntity<MeetingDrafts.View> create(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var created = drafts.create(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key),
                DraftInputs.parseCreate(body));
        return privateResponse(created.created() ? HttpStatus.CREATED : HttpStatus.OK, created.value());
    }

    @PutMapping("/{draftId}")
    ResponseEntity<MeetingDrafts.View> update(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String draftId, @RequestBody JsonNode body) {
        return privateResponse(HttpStatus.OK, drafts.update(parseUuid(teamId), parseUuid(meetingId), parseUuid(draftId),
                accountId(user), DraftInputs.parseUpdate(body)));
    }

    @PostMapping("/{draftId}/build")
    ResponseEntity<MeetingDrafts.View> build(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String draftId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        return privateResponse(HttpStatus.OK, drafts.build(parseUuid(teamId), parseUuid(meetingId), parseUuid(draftId),
                accountId(user), parseUuid(key), expectedVersion(body)));
    }

    @PutMapping("/{draftId}/share")
    ResponseEntity<MeetingDrafts.View> share(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String draftId, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        return privateResponse(HttpStatus.OK, drafts.share(parseUuid(teamId), parseUuid(meetingId), parseUuid(draftId),
                accountId(user), expectedVersion(body)));
    }
}
