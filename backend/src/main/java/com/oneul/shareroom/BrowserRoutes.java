package com.oneul.shareroom;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class BrowserRoutes {
    @GetMapping({"/invite", "/today", "/teams", "/friends", "/friends/study", "/notifications", "/inbox", "/profile", "/support", "/operations", "/teams/{teamId}",
            "/personal-reminders/{id}", "/teams/{teamId}/meetings/{meetingId}", "/teams/{teamId}/meetings/{meetingId}/finalize"})
    String openApp() {
        return "forward:/index.html";
    }
}
