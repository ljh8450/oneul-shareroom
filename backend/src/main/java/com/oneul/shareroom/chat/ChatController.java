package com.oneul.shareroom.chat;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.FileBodyCache;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.meeting.live.application.MeetingConversation;
import com.oneul.shareroom.meeting.web.UploadInput;
import com.oneul.shareroom.notice.application.FriendCheer;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import tools.jackson.databind.JsonNode;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;
import static com.oneul.shareroom.api.ApiRequest.*;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api")
class ChatController {
    private final ChatService chats;
    private final FileBodyCache bodies;
    private final MeetingConversation meetings;
    private static final String MEETING_FILES = "/teams/{teamId}/meetings/{meetingId}/chat/files";

    ChatController(ChatService chats, MeetingConversation meetings, FileBodyCache bodies) {
        this.chats = chats;
        this.meetings = meetings;
        this.bodies = bodies;
    }

    @GetMapping("/friends")
    ResponseEntity<ChatService.Inbox> friends(@AuthenticationPrincipal AccountOidcUser user) {
        return data(chats.friends(accountId(user)));
    }

    @PostMapping("/friends/invitations")
    ResponseEntity<ChatService.Invitation> issue(@AuthenticationPrincipal AccountOidcUser user) {
        return data(chats.issue(accountId(user)));
    }

    @PostMapping("/friends/invitations/preview")
    ResponseEntity<ChatService.Preview> preview(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        return data(chats.preview(accountId(user), boundedText(stringValue(body.path("token")), 64)));
    }

    @PatchMapping("/friends/{id}")
    ResponseEntity<Void> label(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        String note = body.path("note").isNull() ? "" : stringValue(body.path("note")).strip();
        chats.label(accountId(user), parseUuid(id), note.isEmpty() ? null : boundedText(note, 40));
        return done();
    }

    @PostMapping("/friends")
    ResponseEntity<Void> request(@AuthenticationPrincipal AccountOidcUser user, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        if (body.has("token")) chats.requestByInvitation(accountId(user), boundedText(stringValue(body.path("token")), 64));
        else chats.request(accountId(user), parseUuid(stringValue(body.path("accountId"))));
        return done();
    }

    @PostMapping("/friends/{id}/accept")
    ResponseEntity<Void> accept(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id) {
        chats.accept(accountId(user), parseUuid(id));
        return done();
    }

    @DeleteMapping("/friends/{id}")
    ResponseEntity<Void> end(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
                             @RequestParam boolean accepted) {
        chats.end(accountId(user), parseUuid(id), accepted);
        return done();
    }

    @GetMapping("/friends/{id}/chat")
    ResponseEntity<ChatService.History> directHistory(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String id, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String after) {
        return data(chats.directHistory(accountId(user), parseUuid(id), sequence(cursor, Long.MAX_VALUE), sequence(after, 0)));
    }

    @GetMapping("/teams/{id}/chat")
    ResponseEntity<ChatService.History> teamHistory(@AuthenticationPrincipal AccountOidcUser user,
            @PathVariable String id, @RequestParam(required = false) String cursor,
            @RequestParam(required = false) String after) {
        return data(chats.teamHistory(accountId(user), parseUuid(id), sequence(cursor, Long.MAX_VALUE), sequence(after, 0)));
    }

    @PostMapping("/friends/{id}/cheers")
    ResponseEntity<Void> cheer(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        requireObjectSize(body, 1);
        chats.cheer(accountId(user), parseUuid(id), parseUuid(key),
                enumValue(FriendCheer.class, stringValue(body.path("phrase"))));
        return done();
    }

    @PostMapping("/friends/{id}/chat")
    ResponseEntity<Void> sendDirect(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        return sent(chats.sendDirect(accountId(user), parseUuid(id), parseUuid(key), stringValue(body.path("body")), null));
    }

    @PostMapping("/teams/{id}/chat")
    ResponseEntity<Void> sendTeam(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestBody JsonNode body) {
        return sent(chats.sendTeam(accountId(user), parseUuid(id), parseUuid(key), stringValue(body.path("body")), null));
    }

    @PostMapping(value = "/friends/{id}/chat/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Void> sendDirectFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file,
            @RequestParam(defaultValue = "") String body) {
        var upload = UploadInput.chat(file);
        return sent(chats.sendDirect(accountId(user), parseUuid(id), parseUuid(key), upload.caption(body), upload));
    }

    @PostMapping(value = "/teams/{id}/chat/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Void> sendTeamFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file,
            @RequestParam(defaultValue = "") String body) {
        var upload = UploadInput.chat(file);
        return sent(chats.sendTeam(accountId(user), parseUuid(id), parseUuid(key), upload.caption(body), upload));
    }

    private ResponseEntity<Void> sent(java.util.UUID message) {
        if (message == null) return done(); // Idempotent replay has no new live event.
        return ResponseEntity.noContent().header("Cache-Control", PRIVATE_NO_STORE)
                .header("X-Chat-Message", message.toString()).build();
    }

    @PostMapping(value = MEETING_FILES, consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<Void> sendMeetingFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @RequestHeader("Idempotency-Key") String key, @RequestParam MultipartFile file,
            @RequestParam(defaultValue = "") String body) {
        var upload = UploadInput.chat(file);
        meetings.postChat(parseUuid(teamId), parseUuid(meetingId), accountId(user), parseUuid(key), upload.caption(body), upload);
        return done();
    }

    @GetMapping("/friends/{id}/chat/files/{messageId}")
    ResponseEntity<byte[]> directFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @PathVariable String messageId, @RequestParam(defaultValue = "false") boolean preview,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String previous) {
        var actor = accountId(user);
        var message = parseUuid(messageId);
        return bodies.read(FileBodyCache.Source.FRIEND, message, actor, preview, previous,
                cached -> chats.directFile(actor, parseUuid(id), message, cached));
    }

    @GetMapping("/teams/{id}/chat/files/{messageId}")
    ResponseEntity<byte[]> teamFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String id,
            @PathVariable String messageId, @RequestParam(defaultValue = "false") boolean preview,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String previous) {
        var actor = accountId(user);
        var message = parseUuid(messageId);
        return bodies.read(FileBodyCache.Source.TEAM, message, actor, preview, previous,
                cached -> chats.teamFile(actor, parseUuid(id), message, cached));
    }

    @GetMapping(MEETING_FILES + "/{messageId}")
    ResponseEntity<byte[]> meetingFile(@AuthenticationPrincipal AccountOidcUser user, @PathVariable String teamId,
            @PathVariable String meetingId, @PathVariable String messageId,
            @RequestParam(defaultValue = "false") boolean preview,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) String previous) {
        var actor = accountId(user);
        var message = parseUuid(messageId);
        return bodies.read(FileBodyCache.Source.MEETING, message, actor, preview, previous,
                cached -> meetings.chatFile(parseUuid(teamId), parseUuid(meetingId), actor, message, cached));
    }

    private long sequence(String cursor, long absent) {
        if (cursor == null) return absent;
        try {
            long value = Long.parseLong(cursor);
            if (value > 0) return value;
        } catch (NumberFormatException ignored) { }
        throw new ApiFailure(VALIDATION_FAILED);
    }

    private <T> ResponseEntity<T> data(T value) {
        return ResponseEntity.ok().header("Cache-Control", PRIVATE_NO_STORE).body(value);
    }

    private ResponseEntity<Void> done() {
        return ResponseEntity.noContent().header("Cache-Control", PRIVATE_NO_STORE).build();
    }
}
