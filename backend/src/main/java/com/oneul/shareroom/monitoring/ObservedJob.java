package com.oneul.shareroom.monitoring;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface ObservedJob {
    Kind value();

    enum Kind {
        AI("shareroom.ai.jobs.completed");

        final String meter;

        Kind(String meter) {
            this.meter = meter;
        }
    }

    enum Outcome { SUCCESS, DAILY_LIMIT, UNCONFIGURED, FAILED }
}
