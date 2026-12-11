package com.oneul.shareroom.support;

import com.oneul.shareroom.auth.AccountOidcUser;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
class OperatorOverviewController {
    private final OperatorOverview overview;

    OperatorOverviewController(OperatorOverview overview) {
        this.overview = overview;
    }

    @GetMapping("/api/operator/overview")
    ResponseEntity<OperatorOverview.Overview> read(@AuthenticationPrincipal AccountOidcUser user) {
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(overview.read(user));
    }
}
