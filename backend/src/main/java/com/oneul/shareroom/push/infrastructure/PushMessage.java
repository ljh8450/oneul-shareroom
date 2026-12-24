package com.oneul.shareroom.push.infrastructure;

/** Only fixed feature descriptions may appear on a lock screen. Never include names or free text. */
public enum PushMessage {
    FRIEND_REQUEST("친구 요청이 도착했어요."),
    FRIEND_ACCEPTED("친구가 요청을 수락했어요."),
    FRIEND_CHAT("친구 채팅에 새 메시지가 있어요."),
    FRIEND_CHEER("친구가 응원을 보냈어요."),
    FRIEND_CONGRATS("친구가 달성을 축하해 줬어요."),
    TEAM_INVITE("친구가 팀에 초대했어요."),
    TEAM_CHAT("팀 채팅에 새 메시지가 있어요."),
    MEETING_CHAT("통화 채팅에 새 메시지가 있어요."),
    TEAM_CHEER("팀에서 응원을 받았어요."),
    TEAM_CONGRATS("팀에서 달성 축하를 받았어요."),
    TEAM_NOTICE("새 팀 공지가 올라왔어요."),
    DIRECT_NOTICE("나에게 보낸 팀 알림이 있어요."),
    MEETING_SCHEDULE("팀 회차 일정이 변경됐어요."),
    MEETING_PREPARATION("다음 회차 준비 사항을 확인하세요."),
    MEETING_MINUTES("새 회의록이 공개됐어요."),
    MINUTES_ASSIGNMENT("회의록에서 담당자로 지정됐어요."),
    LEADER_PREP("팀장 준비 · 진행 순서와 준비 상태를 확인하세요."),
    MEMBER_PREP("멤버 준비 · 회차 자료와 내 담당 항목을 확인하세요."),
    PERSONAL_TASK("할 일 알림 시간이에요."),
    PERSONAL_EVENT("개인 일정 알림 시간이에요."),
    PERSONAL_ROUTINE("루틴 알림 시간이에요.");

    private final String body;

    PushMessage(String body) { this.body = body; }
    public String body() { return body; }
}
