package com.oneul.shareroom.meeting.live.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.domain.CatalogPage;
import com.oneul.shareroom.meeting.live.application.FeedbackTransfers;
import com.oneul.shareroom.meeting.live.application.MeetingConversation;
import com.oneul.shareroom.meeting.live.application.PresentationStages;
import com.oneul.shareroom.meeting.live.infrastructure.MeetingEvents;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.api.ApiRequest.optionalUuid;
import static com.oneul.shareroom.api.ApiRequest.parseUuid;
import static com.oneul.shareroom.api.ApiRequest.requireObjectSize;
import static com.oneul.shareroom.api.ApiRequest.requiredText;
import static com.oneul.shareroom.api.ApiRequest.boundedText;
import static com.oneul.shareroom.api.ApiRequest.stringValue;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;
import static com.oneul.shareroom.meeting.web.TeamCatalogController.privateResponse;

@RestController
class LiveMeetingController {
    private static final String ROOM = "/api/teams/{teamId}/meetings/{meetingId}";
    private final PresentationStages stages;
    private final MeetingConversation conversation;
    private final FeedbackTransfers transfers;
    private final MeetingEvents events;

    LiveMeetingController(PresentationStages stages, MeetingConversation conversation, FeedbackTransfers transfers, MeetingEvents events) {
        this.stages = stages;
        this.conversation = conversation;
        this.transfers = transfers;
        this.events = events;
    }

    @GetMapping("/api/today/live-stages")
    ResponseEntity<PresentationStages.LiveStages> today(@AuthenticationPrincipal AccountOidcUser user) {
        return privateResponse(HttpStatus.OK, stages.today(accountId(user)));
    }

    @GetMapping(ROOM + "/stage")
    ResponseEntity<PresentationStages.Stage> stage(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId) {
        return privateResponse(HttpStatus.OK, stages.get(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @GetMapping(ROOM + "/stage/decks")
    ResponseEntity<CatalogPage<PresentationStages.Deck>> decks(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, stages.decks(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                optionalUuid(cursor), CatalogPage.limit(limit)));
    }

    @PutMapping(ROOM + "/stage")
    ResponseEntity<PresentationStages.Stage> stageWrite(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @RequestBody JsonNode body) {
        return privateResponse(HttpStatus.OK, stages.set(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                LiveMeetingWrite.stage(body)));
    }

    @GetMapping(ROOM + "/feedback")
    ResponseEntity<CatalogPage<MeetingConversation.Feedback>> feedback(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, conversation.listFeedback(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                LiveMeetingWrite.before(cursor), CatalogPage.limit(limit)));
    }

    @PostMapping(ROOM + "/feedback")
    ResponseEntity<MeetingConversation.Feedback> postFeedback(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        var result = conversation.postFeedback(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key),
                LiveMeetingWrite.feedback(body));
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    @PatchMapping(ROOM + "/feedback/{feedbackId}")
    ResponseEntity<MeetingConversation.Feedback> editFeedback(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @PathVariable String feedbackId, @RequestBody JsonNode body) {
        return privateResponse(HttpStatus.OK, conversation.editFeedback(parseUuid(teamId), parseUuid(meetingId),
                parseUuid(feedbackId), accountId(user), LiveMeetingWrite.feedbackUpdate(body)));
    }

    @GetMapping(ROOM + "/feedback-transfers")
    ResponseEntity<FeedbackTransfers.TransferHistory> transferHistory(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(HttpStatus.OK, transfers.history(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PostMapping(ROOM + "/feedback-transfers")
    ResponseEntity<FeedbackTransfers.TransferResult> transfer(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        var result = transfers.transfer(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key), LiveMeetingWrite.transfer(body));
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    @GetMapping(ROOM + "/followup-agenda")
    ResponseEntity<FeedbackTransfers.Agenda> agenda(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(HttpStatus.OK, transfers.agenda(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @GetMapping(ROOM + "/chat")
    ResponseEntity<MeetingConversation.ChatHistory> chat(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String after, @RequestParam(defaultValue = "20") String limit) {
        return privateResponse(HttpStatus.OK, conversation.listChat(parseUuid(teamId), parseUuid(meetingId), accountId(user),
                LiveMeetingWrite.before(cursor), LiveMeetingWrite.after(after), CatalogPage.limit(limit)));
    }

    @PostMapping(ROOM + "/chat")
    ResponseEntity<MeetingConversation.Chat> postChat(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key,
            @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        String message = boundedText(stringValue(body.path("body")), 2000);
        if (message.isBlank()) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        var result = conversation.postChat(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key),
                message, null);
        return privateResponse(result.created() ? HttpStatus.CREATED : HttpStatus.OK, result.value());
    }

    @GetMapping(ROOM + "/chat/notice-source")
    ResponseEntity<MeetingConversation.ChatSource> noticeSource(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId) {
        return privateResponse(HttpStatus.OK, conversation.noticeSource(parseUuid(teamId), parseUuid(meetingId), accountId(user)));
    }

    @PutMapping(ROOM + "/chat/notice-source")
    ResponseEntity<MeetingConversation.ChatSource> selectSource(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String teamId, @PathVariable String meetingId, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        return privateResponse(HttpStatus.OK, conversation.selectNoticeSource(parseUuid(teamId), parseUuid(meetingId),
                accountId(user), parseUuid(stringValue(body.path("messageId")))));
    }

    @GetMapping(path = ROOM + "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    ResponseEntity<SseEmitter> subscribe(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @RequestParam(required = false) String consent, HttpServletRequest request) {
        var session = request.getSession(false);
        if (session == null) throw new ApiFailure(AUTH_REQUIRED);
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .header("X-Accel-Buffering", "no")
                .body(events.subscribe(parseUuid(teamId), parseUuid(meetingId), accountId(user), session.getId(),
                        "1".equals(consent)));
    }
}
