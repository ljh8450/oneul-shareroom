package com.oneul.shareroom.meeting;

import java.util.List;
import java.util.UUID;
import com.oneul.shareroom.api.ApiFailure;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import static com.oneul.shareroom.api.ApiFailure.Reason.AUTH_REQUIRED;
import static com.oneul.shareroom.meeting.TeamCatalogController.privateResponse;

@RestController
class NativeScreenController {
    private final MeetingMedia media;

    NativeScreenController(MeetingMedia media) { this.media = media; }

    @PostMapping("/api/native-screen/lease")
    ResponseEntity<List<UUID>> lease(@RequestHeader(value = "Authorization", defaultValue = "") String authorization,
            @RequestParam(defaultValue = "false") boolean stop) {
        if (!authorization.startsWith("Bearer ")) throw new ApiFailure(AUTH_REQUIRED);
        return privateResponse(HttpStatus.OK, media.checkNativeScreen(authorization.substring(7), stop));
    }
}
