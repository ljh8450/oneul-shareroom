package com.oneul.shareroom.meeting.live.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.live.application.MeetingMedia;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.*;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.privateResponse;

@RestController
@RequestMapping("/api/teams/{teamId}/meetings/{meetingId}/media-session")
class MeetingMediaController {
    private final MeetingMedia media;

    MeetingMediaController(MeetingMedia media) { this.media = media; }

    @ModelAttribute(value = "room", binding = false)
    MeetingMedia.Access access(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null) throw new ApiFailure(AUTH_REQUIRED);
        return new MeetingMedia.Access(parseUuid(teamId), parseUuid(meetingId), accountId(user), session.getId());
    }

    @PostMapping
    ResponseEntity<MeetingMedia.State> join(@ModelAttribute("room") MeetingMedia.Access room,
            @RequestHeader("Idempotency-Key") String id) {
        return privateResponse(HttpStatus.OK, media.join(room, parseUuid(id)));
    }

    @PostMapping("/{id}/sync")
    ResponseEntity<MeetingMedia.State> sync(@ModelAttribute("room") MeetingMedia.Access room, @PathVariable String id,
            @RequestParam(defaultValue = "0") long after) {
        return privateResponse(HttpStatus.OK, media.sync(room, parseUuid(id), after));
    }

    @PutMapping("/{id}/sources/{source}")
    ResponseEntity<Void> publish(@ModelAttribute("room") MeetingMedia.Access room, @PathVariable String id,
            @PathVariable String source, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        if (!body.path("enabled").isBoolean()) throw new ApiFailure(VALIDATION_FAILED);
        media.publish(room, parseUuid(id), enumValue(MeetingMedia.Source.class, source), body.path("enabled").asBoolean());
        return privateResponse(HttpStatus.NO_CONTENT, null);
    }

    @PostMapping("/{id}/native-screen")
    ResponseEntity<java.util.Map<String, String>> nativeScreen(@ModelAttribute("room") MeetingMedia.Access room,
            @PathVariable String id) {
        return privateResponse(HttpStatus.OK, java.util.Map.of("grant", media.startNativeScreen(room, parseUuid(id))));
    }

    @PutMapping("/{id}/signals/{recipient}")
    ResponseEntity<Void> signal(@ModelAttribute("room") MeetingMedia.Access room, @PathVariable String id,
            @PathVariable String recipient, @RequestBody JsonNode body) {
        requireObjectSize(body, 2);
        media.signal(room, parseUuid(id), parseUuid(recipient), stringValue(body.path("type")), stringValue(body.path("sdp")));
        return privateResponse(HttpStatus.NO_CONTENT, null);
    }

    @DeleteMapping("/{id}")
    ResponseEntity<Void> leave(@ModelAttribute("room") MeetingMedia.Access room, @PathVariable String id) {
        media.leave(room, parseUuid(id));
        return privateResponse(HttpStatus.NO_CONTENT, null);
    }
}
