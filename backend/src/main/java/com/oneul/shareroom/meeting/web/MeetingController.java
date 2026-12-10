package com.oneul.shareroom.meeting.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.MeetingService;
import com.oneul.shareroom.meeting.domain.Meeting;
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

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/teams/{teamId}/meetings")
class MeetingController {
    private final MeetingService meetings;

    MeetingController(MeetingService meetings) {
        this.meetings = meetings;
    }

    @PostMapping
    ResponseEntity<Meeting> create(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @RequestBody JsonNode body) {
        var meeting = meetings.create(parseUuid(teamId), accountId(user), MeetingInputs.parse(body));
        return ResponseEntity.status(HttpStatus.CREATED).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(meeting);
    }

    @GetMapping
    ResponseEntity<MeetingService.MeetingList> list(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(meetings.list(parseUuid(teamId), accountId(user)));
    }

    @GetMapping("/{meetingId}")
    ResponseEntity<MeetingService.MeetingDetail> detail(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(meetings.detail(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PutMapping("/{meetingId}/schedule")
    ResponseEntity<Meeting> updateSchedule(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        var meeting = meetings.updateSchedule(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                MeetingInputs.parseSchedule(body));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(meeting);
    }

    @PutMapping("/{meetingId}/reminder")
    ResponseEntity<MeetingService.ReminderSetting> setReminder(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        var enabled = body.path("enabled");
        if (!enabled.isBoolean()) {
            throw new ApiFailure(VALIDATION_FAILED);
        }
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(meetings.setReminder(parseUuid(teamId), parseUuid(meetingId), accountId(user), enabled.asBoolean()));
    }

    @PostMapping("/{meetingId}/cancel")
    ResponseEntity<Meeting> cancel(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        var meeting = meetings.cancel(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                MeetingInputs.parseCancelVersion(body));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(meeting);
    }

    @PostMapping("/{meetingId}/preparations")
    ResponseEntity<Meeting.Preparation> addPreparation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var added = meetings.addPreparation(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                parseUuid(key), MeetingInputs.parsePreparation(body));
        var status = added.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(added.preparation());
    }

    @PostMapping("/{meetingId}/finalize")
    ResponseEntity<MeetingService.FinalizeResult> finalizeMeeting(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        var finalized = meetings.finalizeMeeting(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                parseUuid(key), MeetingInputs.parseFinalize(body));
        var status = finalized.created() ? HttpStatus.CREATED : HttpStatus.OK;
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(finalized.result());
    }

    @PutMapping("/{meetingId}/preparations/{preparationId}")
    ResponseEntity<Meeting.Preparation> editPreparation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String preparationId,
            @RequestBody JsonNode body) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(meetings.editPreparation(parseUuid(teamId), parseUuid(meetingId), parseUuid(preparationId),
                        accountId(user), MeetingInputs.parsePreparationUpdate(body)));
    }

    @DeleteMapping("/{meetingId}/preparations/{preparationId}")
    ResponseEntity<Void> revokePreparation(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String preparationId,
            @RequestParam int expectedVersion) {
        if (expectedVersion < 1) throw new ApiFailure(VALIDATION_FAILED);
        meetings.revokePreparation(parseUuid(teamId), parseUuid(meetingId), parseUuid(preparationId),
                accountId(user), expectedVersion);
        return ResponseEntity.noContent().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).build();
    }
}
