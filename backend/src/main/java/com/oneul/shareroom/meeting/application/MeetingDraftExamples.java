package com.oneul.shareroom.meeting.application;

import java.util.ArrayList;
import java.util.List;

import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Block;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Content;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Interview;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Purpose;
import com.oneul.shareroom.meeting.domain.MeetingDraftWrite.Role;

final class MeetingDraftExamples {
    private MeetingDraftExamples() {}

    static Content build(Purpose purpose, String topic, Interview interview, String templateBody) {
        var blocks = new ArrayList<>(interview == null ? agenda(purpose, topic) : presentation(interview, purpose));
        if (templateBody != null) {
            if (interview == null) {
                blocks.addFirst(new Block("선택한 진행 양식", templateBody, null));
            } else {
                blocks.add(new Block("참고 양식", templateBody, "진행 전에 선택한 양식을 확인합니다."));
            }
        }
        return new Content(List.copyOf(blocks), interview);
    }

    private static List<Block> agenda(Purpose purpose, String topic) {
        if (purpose == Purpose.STUDY) {
            return List.of(
                    new Block("스터디 안건", topic + "\n함께 읽고 확인할 내용을 정합니다.", null),
                    new Block("진행 순서", "각자 준비한 내용을 공유합니다.\n원문을 함께 확인하고 이해가 다른 부분을 토론합니다.", null),
                    new Block("마무리", "남은 질문을 모으고 다음에 읽을 범위와 준비할 내용을 정합니다.", null));
        }
        return List.of(
                new Block("프로젝트 안건", topic + "\n이번 회차의 목표와 결정할 항목을 확인합니다.", null),
                new Block("진행 순서", "진행 상황과 막힌 일을 확인합니다.\n참고 자료를 검토하고 실행할 안을 선택합니다.", null),
                new Block("결정과 다음 작업", "결정 사항과 근거를 기록하고 담당자와 기한을 정합니다.", null));
    }

    private static List<Block> presentation(Interview answer, Purpose purpose) {
        boolean facilitator = answer.role() == Role.FACILITATOR;
        String next = purpose == Purpose.STUDY ? "이해한 내용과 다음에 더 확인할 질문을 모읍니다."
                : "의견을 모아 결정할 내용과 후속 작업을 확인합니다.";
        return List.of(
                new Block(answer.topic(), answer.message(), facilitator
                        ? "회차의 목적과 발표 순서를 안내합니다." : "청중이 기억할 핵심 메시지를 먼저 소개합니다."),
                new Block(facilitator ? "함께 볼 근거" : "발표 사례", answer.evidence(),
                        facilitator ? "근거를 함께 검토하고 참가자에게 의견을 요청합니다." : "사례가 핵심 메시지를 어떻게 뒷받침하는지 설명합니다."),
                new Block(facilitator ? "오늘 함께 정할 것" : "확인 질문", next,
                        facilitator ? "나온 의견을 정리해 다음 행동을 확인합니다." : "질문을 받고 설명이 필요한 부분을 다시 짚습니다."));
    }
}
