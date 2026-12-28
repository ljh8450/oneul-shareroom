package com.oneul.shareroom.api;

import org.springframework.http.HttpStatus;

public final class ApiFailure extends RuntimeException {
    public enum Reason {
        AUTH_REQUIRED(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요."),
        VALIDATION_FAILED(HttpStatus.BAD_REQUEST, "입력값을 확인해 주세요."),
        FILE_TYPE_UNSUPPORTED(HttpStatus.BAD_REQUEST, "파일 형식과 내용을 확인해 주세요. 암호나 매크로가 있는 문서는 지원하지 않아요. 캡처는 PNG와 JPEG만 가능해요."),
        FILE_TOO_LARGE(HttpStatus.valueOf(413), "첨부 파일은 10 MiB까지 올릴 수 있어요."),
        DRAFT_SOURCE_UNAVAILABLE(HttpStatus.NOT_FOUND, "참고 자료나 양식에 접근할 수 없어요."),
        FORBIDDEN(HttpStatus.FORBIDDEN, "이 작업을 할 권한이 없어요."),
        NOT_FOUND(HttpStatus.NOT_FOUND, "항목을 찾을 수 없어요."),
        AI_PAUSED(HttpStatus.SERVICE_UNAVAILABLE, "AI 처리를 잠시 중지했어요. 잠시 후 다시 시도해 주세요."),
        BILLING_UNAVAILABLE(HttpStatus.SERVICE_UNAVAILABLE, "결제 연결을 확인한 뒤 다시 시도해 주세요."),
        BILLING_STATE_CONFLICT(HttpStatus.CONFLICT, "구독 상태를 새로 확인해 주세요."),
        INVALID_PROVIDER_SIGNATURE(HttpStatus.UNAUTHORIZED, "결제 이벤트 서명을 확인해 주세요."),
        SERVER_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "잠시 후 다시 시도해 주세요."),
        PUSH_ENDPOINT_CONFLICT(HttpStatus.CONFLICT, "이 기기에서 새 알림 구독을 만든 뒤 다시 시도해 주세요."),
        ACTIVE_MEETING_EXISTS(HttpStatus.CONFLICT, "진행 중인 회차가 있어요. 회차 목록을 확인해 주세요."),
        VERSION_CONFLICT(HttpStatus.CONFLICT, "다른 화면의 변경 사항을 확인해 주세요."),
        ATTENDANCE_NOT_CONFIRMED(HttpStatus.CONFLICT, "참석 상태를 확정한 뒤 불참 안내를 보낼 수 있어요."),
        NOTICE_ALREADY_PUBLISHED(HttpStatus.CONFLICT, "이미 발송된 공지예요."),
        SUPPORT_TICKET_CLOSED(HttpStatus.CONFLICT, "완료된 문의예요."),
        DELIVERY_NOT_RETRYABLE(HttpStatus.CONFLICT, "현재 상태에서는 이 발송을 다시 예약할 수 없어요."),
        REVIEW_NOT_READY(HttpStatus.CONFLICT, "회차에서 요청된 참석이나 회의록을 먼저 확정해 주세요."),
        ENTITLEMENT_REQUIRED(HttpStatus.FORBIDDEN, "현재 팀의 이용 범위에서 이 기능을 열 수 없어요."),
        INCIDENT_STATE_CONFLICT(HttpStatus.CONFLICT, "현재 상태에서는 이 장애를 처리할 수 없어요."),
        SHARE_ALREADY_PUBLISHED(HttpStatus.CONFLICT, "이 회차의 기존 공개본을 철회한 뒤 다시 공유해 주세요."),
        INVALID_MEETING_STATE(HttpStatus.CONFLICT, "마무리되거나 취소된 회차의 일정은 바꿀 수 없어요."),
        SCREEN_IN_USE(HttpStatus.CONFLICT, "화면 공유는 통화당 최대 3명, 한 사람당 한 화면까지 가능해요."),
        IDEMPOTENCY_KEY_REUSED(HttpStatus.CONFLICT, "이전 요청과 내용이 달라요. 저장 결과를 확인해 주세요."),
        INVITE_USED(HttpStatus.CONFLICT, "이미 사용한 초대예요. 팀장에게 새 초대를 요청해 주세요."),
        LEADER_REQUIRED(HttpStatus.CONFLICT, "팀에는 팀장이 한 명 필요해요."),
        INVITE_UNAVAILABLE(HttpStatus.GONE, "초대가 만료됐거나 취소됐어요. 팀장에게 새 초대를 요청해 주세요.");

        final HttpStatus status;
        final String message;

        Reason(HttpStatus status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    final Reason reason;

    public ApiFailure(Reason reason) {
        this(reason, reason.message);
    }

    public ApiFailure(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }
}
