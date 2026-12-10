package com.oneul.shareroom.auth;

import java.io.IOException;
import java.util.UUID;

import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

@Component
public class ApiSecurityErrors {
    public static final String PRIVATE_NO_STORE = "private, no-store";
    private final ObjectMapper json;

    ApiSecurityErrors(ObjectMapper json) {
        this.json = json;
    }

    public void loginRequired(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.UNAUTHORIZED, "AUTH_REQUIRED", "다시 로그인해 주세요.");
    }

    public void invalidCsrf(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.FORBIDDEN, "CSRF_INVALID", "요청을 다시 시도해 주세요.");
    }

    public void forbidden(HttpServletResponse response) throws IOException {
        write(response, HttpStatus.FORBIDDEN, "FORBIDDEN", "이 작업을 할 권한이 없어요.");
    }

    public void write(HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        write(response, status, code, message, UUID.randomUUID());
    }

    public void write(HttpServletResponse response, HttpStatus status, String code, String message, UUID requestId)
            throws IOException {
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, PRIVATE_NO_STORE);
        json.writeValue(response.getOutputStream(), new ApiError(code, message, requestId.toString()));
    }

    private record ApiError(String code, String message, String requestId) {
    }
}
