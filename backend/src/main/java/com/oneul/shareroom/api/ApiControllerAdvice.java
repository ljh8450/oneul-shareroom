package com.oneul.shareroom.api;

import java.io.IOException;

import com.oneul.shareroom.auth.ApiSecurityErrors;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
        "com.oneul.shareroom.today", "com.oneul.shareroom.push", "com.oneul.shareroom.account", "com.oneul.shareroom.notice",
        "com.oneul.shareroom.support", "com.oneul.shareroom.ai", "com.oneul.shareroom.billing"})
class ApiControllerAdvice {
    private static final Logger LOG = LoggerFactory.getLogger(ApiControllerAdvice.class);
    private final ApiSecurityErrors errors;

    ApiControllerAdvice(ApiSecurityErrors errors) {
        this.errors = errors;
    }

    @ExceptionHandler(ApiFailure.class)
    void apiFailure(ApiFailure failure, HttpServletResponse response) throws IOException {
        var reason = failure.reason;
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

    @ExceptionHandler(DataAccessException.class)
    void storageFailure(DataAccessException failure, HttpServletResponse response) throws IOException {
        LOG.error("API storage operation failed ({})", failure.getClass().getSimpleName());
        errors.write(response, HttpStatus.INTERNAL_SERVER_ERROR, "SERVER_ERROR", "잠시 후 다시 시도해 주세요.");
    }
}
