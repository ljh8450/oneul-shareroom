package com.oneul.shareroom.notice.infrastructure;

import com.oneul.shareroom.notice.application.Notices;
import com.oneul.shareroom.notice.application.TeamNoticeAutomation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "shareroom.notices.scheduler.enabled", matchIfMissing = true)
class NoticeSchedule {
    private final Notices notices;
    private final TeamNoticeAutomation automation;

    NoticeSchedule(Notices notices, TeamNoticeAutomation automation) {
        this.automation = automation;
        this.notices = notices;
    }

    @Scheduled(fixedDelay = 1_000)
    void publishAutomatic() {
        for (int count = 0; count < 12 && automation.publishNext(); count++) {
            // Commit each recipient together with its device attempts.
        }
    }

    @Scheduled(fixedDelay = 1_000)
    void publishDue() {
        for (int count = 0; count < 12 && notices.publishNext(); count++) {
            // Each publication commits separately so later reservations are recoverable.
        }
    }
}
