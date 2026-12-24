package com.oneul.shareroom.notice.infrastructure;

import com.oneul.shareroom.notice.application.Notices;
import com.oneul.shareroom.notice.application.TeamNoticeAutomation;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "shareroom.notices.scheduler.enabled", matchIfMissing = true)
public class NoticeSchedule {
    private final Notices notices;
    private final TeamNoticeAutomation automation;

    NoticeSchedule(Notices notices, TeamNoticeAutomation automation) {
        this.automation = automation;
        this.notices = notices;
    }

    public void publishAutomatic() {
        for (int count = 0; count < 12 && automation.publishNext(); count++) {
            // Commit each recipient together with its device attempts.
        }
    }

    public void publishDue() {
        for (int count = 0; count < 12 && notices.publishNext(); count++) {
            // Each publication commits separately so later reservations are recoverable.
        }
    }
}
