package com.oneul.shareroom.today.application;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "shareroom.push.worker.enabled", havingValue = "true")
class RoutineReminderWorker {
    private final Routines routines;

    RoutineReminderWorker(Routines routines) {
        this.routines = routines;
    }

    @Scheduled(fixedDelay = 30_000)
    void prepareToday() {
        routines.prepareReminderDays();
    }
}
