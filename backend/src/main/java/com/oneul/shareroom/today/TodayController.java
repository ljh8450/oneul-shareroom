package com.oneul.shareroom.today;

import com.oneul.shareroom.auth.AccountOidcUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.oneul.shareroom.api.ApiRequest.accountId;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
class TodayController {
    private final TodayService today;

    TodayController(TodayService today) {
        this.today = today;
    }

    @GetMapping("/api/today")
    ResponseEntity<TodayService.Today> getToday(@AuthenticationPrincipal AccountOidcUser user) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE)
                .body(today.get(accountId(user)));
    }
}
