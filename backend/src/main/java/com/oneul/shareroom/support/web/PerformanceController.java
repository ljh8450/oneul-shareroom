package com.oneul.shareroom.support.web;

import com.oneul.shareroom.api.ApiFailure;
import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.auth.ApiSecurityErrors;
import com.oneul.shareroom.support.OperatorScope;
import com.oneul.shareroom.support.ServicePerformance;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
class PerformanceController {
    private final OperatorScope scope;
    private final ServicePerformance performance;

    PerformanceController(OperatorScope scope, ServicePerformance performance) {
        this.scope = scope;
        this.performance = performance;
    }

    @GetMapping("/api/operator/performance")
    ResponseEntity<ServicePerformance.Report> report(@AuthenticationPrincipal AccountOidcUser user,
            @RequestParam(defaultValue = "7") int days) {
        if (!scope.isMaster(user)) throw new ApiFailure(ApiFailure.Reason.FORBIDDEN);
        if (days != 0 && days != 1 && days != 7 && days != 30) throw new ApiFailure(ApiFailure.Reason.VALIDATION_FAILED);
        return ResponseEntity.ok().header("Cache-Control", ApiSecurityErrors.PRIVATE_NO_STORE)
                .body(performance.report(user.getAccountId(), days));
    }
}
