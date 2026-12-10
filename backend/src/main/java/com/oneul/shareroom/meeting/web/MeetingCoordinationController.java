package com.oneul.shareroom.meeting.web;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.application.MeetingCoordination;
import com.oneul.shareroom.meeting.application.MeetingMinutes;
import org.springframework.http.HttpHeaders;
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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/teams/{teamId}/meetings/{meetingId}")
class MeetingCoordinationController {
    private final MeetingCoordination coordination;
    private final MeetingMinutes minutes;

    MeetingCoordinationController(MeetingCoordination coordination, MeetingMinutes minutes) {
        this.coordination = coordination;
        this.minutes = minutes;
    }

    @GetMapping("/availability")
    ResponseEntity<MeetingCoordination.AvailabilityList> availability(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(coordination.availability(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PutMapping("/availability/me")
    ResponseEntity<MeetingCoordination.Availability> setAvailability(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        return privateResponse(coordination.setAvailability(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                CoordinationInputs.parseCandidates(body)));
    }

    @GetMapping("/attendance")
    ResponseEntity<MeetingCoordination.AttendanceView> attendance(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(coordination.attendance(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PutMapping("/attendance")
    ResponseEntity<MeetingCoordination.AttendanceView> setAttendance(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        return privateResponse(coordination.setAttendance(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                CoordinationInputs.parseAttendance(body)));
    }

    @GetMapping("/minutes/draft")
    ResponseEntity<MeetingMinutes.DraftResult> draft(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(minutes.draft(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PutMapping("/minutes/draft")
    ResponseEntity<MeetingMinutes.Draft> saveDraft(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        return privateResponse(minutes.saveDraft(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                CoordinationInputs.parseDraft(body)));
    }

    @GetMapping("/minutes")
    ResponseEntity<MeetingMinutes.Publication> publication(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(minutes.publication(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PostMapping("/minutes")
    ResponseEntity<MeetingMinutes.Publication> publish(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        var result = minutes.publish(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key),
                CoordinationInputs.parsePublish(body));
        return ResponseEntity.status(result.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(result.publication());
    }

    @GetMapping("/minutes/{publicationId}")
    ResponseEntity<MeetingMinutes.Publication> publicationById(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String publicationId) {
        return privateResponse(minutes.publicationById(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                parseUuid(publicationId)));
    }

    private static <T> ResponseEntity<T> privateResponse(T data) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(data);
    }
}
