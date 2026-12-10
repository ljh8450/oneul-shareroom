package com.oneul.shareroom.ai.web;

import com.oneul.shareroom.ai.infrastructure.AiCallUsage;

import java.time.LocalDate;
import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.support.OperatorScope;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import static com.oneul.shareroom.api.ApiFailure.Reason.FORBIDDEN;
import static com.oneul.shareroom.auth.ApiSecurityErrors.PRIVATE_NO_STORE;

@RestController
@RequestMapping("/api/operator")
public class AiUsageController {
    private final OperatorScope scope;
    private final AiCallUsage usage;

    AiUsageController(OperatorScope scope, AiCallUsage usage) {
        this.scope = scope;
        this.usage = usage;
    }

    @GetMapping("/ai-usage")
    public ResponseEntity<AiCallUsage.Report> usage(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(required = false) LocalDate date) {
        if (!scope.canReadAiUsage(user)) throw new ApiFailure(FORBIDDEN);
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE).body(usage.report(date));
    }
}
