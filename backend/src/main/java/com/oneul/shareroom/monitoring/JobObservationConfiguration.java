package com.oneul.shareroom.monitoring;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import java.util.Locale;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.support.AopUtils;
import org.springframework.aop.Advisor;
import org.springframework.aop.support.DefaultPointcutAdvisor;
import org.springframework.aop.support.annotation.AnnotationMatchingPointcut;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.annotation.Role;
import org.springframework.core.Ordered;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Configuration(proxyBeanMethods = false)
@Profile("metrics")
class JobObservationConfiguration {
    @Bean
    MeterBinder jobOutcomes() {
        return registry -> {
            for (ObservedJob.Kind job : ObservedJob.Kind.values()) {
                for (ObservedJob.Outcome outcome : ObservedJob.Outcome.values()) {
                    counter(registry, job, outcome);
                }
            }
        };
    }

    @Bean
    @Role(BeanDefinition.ROLE_INFRASTRUCTURE)
    static Advisor committedJobObservation(ObjectProvider<MeterRegistry> registry) {
        var pointcut = new AnnotationMatchingPointcut(null, ObservedJob.class);
        var advisor = new DefaultPointcutAdvisor(pointcut, (MethodInterceptor) invocation -> {
            Object result = invocation.proceed();
            if (result instanceof ObservedJob.Outcome outcome) {
                var method = AopUtils.getMostSpecificMethod(invocation.getMethod(), invocation.getThis().getClass());
                var job = method.getAnnotation(ObservedJob.class).value();
                recordAfterCommit(counter(registry.getObject(), job, outcome));
            }
            return result;
        });
        // Run outside the transaction interceptor so a commit failure never emits a result.
        advisor.setOrder(Ordered.LOWEST_PRECEDENCE - 1);
        return advisor;
    }

    private static Counter counter(MeterRegistry registry, ObservedJob.Kind job, ObservedJob.Outcome outcome) {
        return registry.counter(job.meter, "outcome", outcome.name().toLowerCase(Locale.ROOT));
    }

    private static void recordAfterCommit(Counter counter) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    counter.increment();
                }
            });
        } else {
            counter.increment();
        }
    }
}
