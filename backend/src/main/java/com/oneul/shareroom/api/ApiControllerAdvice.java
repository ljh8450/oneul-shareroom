package com.oneul.shareroom.api;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

import com.oneul.shareroom.auth.AccountOidcUser;
import com.oneul.shareroom.incident.MeetingFailureQueue;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.servlet.HandlerMapping;

import com.oneul.shareroom.auth.ApiSecurityErrors;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;

import static com.oneul.shareroom.api.ApiFailure.Reason.VALIDATION_FAILED;

@RestControllerAdvice(basePackages = {"com.oneul.shareroom.team", "com.oneul.shareroom.meeting",
        "com.oneul.shareroom.chat", "com.oneul.shareroom.study",
        "com.oneul.shareroom.today", "com.oneul.shareroom.push", "com.oneul.shareroom.account", "com.oneul.shareroom.notice",
        "com.oneul.shareroom.support", "com.oneul.shareroom.ai", "com.oneul.shareroom.billing", "com.oneul.shareroom.entitlement"})
class ApiControllerAdvice {
    private static final Logger LOG = LoggerFactory.getLogger(ApiControllerAdvice.class);
    private final ApiSecurityErrors errors;

    private final MeetingFailureQueue meetingFailures;
    private final String release;
    private static final Set<String> WRITES = Set.of("POST", "PUT", "PATCH", "DELETE");

    ApiControllerAdvice(ApiSecurityErrors errors, MeetingFailureQueue meetingFailures,
            @Value("${RENDER_GIT_COMMIT:local}") String commit) {
        this.release = commit.matches("[a-fA-F0-9]{7,64}") ? commit : "local";
        this.meetingFailures = meetingFailures;
        this.errors = errors;
    }

    @ExceptionHandler(WriteBudgets.Limited.class)
    void limited(WriteBudgets.Limited failure, HttpServletResponse response) throws IOException {
        response.setHeader("Retry-After", Integer.toString(failure.retrySeconds));
        errors.write(response, HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED", failure.getMessage());
    }

    @ExceptionHandler(ApiFailure.class)
    void apiFailure(ApiFailure failure, HttpServletResponse response) throws IOException {
        var reason = failure.reason;
        if (reason == ApiFailure.Reason.AI_PAUSED) response.setHeader("Retry-After", "60");
        errors.write(response, reason.status, reason.name(), failure.getMessage());
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MissingRequestHeaderException.class,
            MissingServletRequestParameterException.class, MissingServletRequestPartException.class, MultipartException.class})
    void badInput(HttpServletResponse response) throws IOException {
        apiFailure(new ApiFailure(VALIDATION_FAILED), response);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    void excessiveUpload(HttpServletResponse response) throws IOException {
        apiFailure(new ApiFailure(ApiFailure.Reason.FILE_TOO_LARGE), response);
    }

    @ExceptionHandler({DataAccessException.class, CannotCreateTransactionException.class})
    void storageFailure(RuntimeException failure, HttpServletRequest request, HttpServletResponse response) throws IOException {
        var route = String.valueOf(request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE));
        UUID reference = UUID.randomUUID();
        boolean meeting = (route.equals("/api/teams/{teamId}/meetings") || route.startsWith("/api/teams/{teamId}/meetings/"))
                && WRITES.contains(request.getMethod());
        // The platform log stream receives the correlation record even if local persistence fails.
        LOG.error("storage_failure requestId={} release={} route={} error={}", reference, release,
                meeting ? "meeting_write" : "other", failure instanceof CannotCreateTransactionException ? "transaction" : "database");
        if (meeting && request.getUserPrincipal() instanceof Authentication auth
                && auth.getPrincipal() instanceof AccountOidcUser user) {
            if (meetingFailures.record(reference, user.getAccountId())) {
                response.setHeader("X-Meeting-Failure-Reference", reference.toString());
                errors.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "SERVER_ERROR",
                        "저장 결과를 확인해 주세요.", reference);
                return;
            }
        }
        errors.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "SERVER_ERROR", "잠시 후 다시 시도해 주세요.", reference);
    }
}
