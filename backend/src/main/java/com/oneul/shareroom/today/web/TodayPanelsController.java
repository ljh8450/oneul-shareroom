package com.oneul.shareroom.today.web;

import java.util.Collections;
import java.util.List;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.api.ApiRequest;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.today.application.TodayPanels;
import com.oneul.shareroom.today.domain.PlannerChanges;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
class TodayPanelsController {
    private final TodayPanels panels;

    TodayPanelsController(TodayPanels panels) {
        this.panels = panels;
    }

    @GetMapping("/api/today/panels")
    ResponseEntity<TodayPanels.Snapshot> panels(@AuthenticationPrincipal AccountOidcUser user,
            HttpServletRequest request) {
        var actor = ApiRequest.accountId(user);
        if (!Collections.list(request.getHeaders("X-Expected-Account")).equals(List.of(actor.toString()))) {
            throw new ApiFailure(ApiFailure.Reason.FORBIDDEN);
        }
        var dates = request.getParameterValues("date");
        if (dates == null || dates.length != 1) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(panels.load(actor, PlannerChanges.date(dates[0])));
    }
}
