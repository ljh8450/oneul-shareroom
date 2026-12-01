package com.oneul.shareroom.team;

import org.springframework.http.HttpStatus;

final class TeamFailure extends RuntimeException {
    enum Reason {
        AUTH_REQUIRED(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."),
        VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
        NOT_FOUND(HttpStatus.NOT_FOUND, "항목을 찾을 수 없어요."),
        IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "이전 요청과 이름이 달라요. 팀 목록을 확인해 주세요.");

        final HttpStatus status;
        final String message;

        Reason(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    final Reason reason;

    TeamFailure(Reason reason) {
        super(reason.message);
        this.reason = reason;
    }
}
