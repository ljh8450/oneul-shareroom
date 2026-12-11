package com.oneul.shareroom.monitoring;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;

class JobObservationConfigurationTest {
    @Test
    void recordsOnlyCommittedOutcomesAndIgnoresUnfinishedWork() {
        var registry = new SimpleMeterRegistry();
        try {
            var beans = new StaticListableBeanFactory(Map.of("meterRegistry", registry));
            var factory = new ProxyFactory(new Job());
            factory.addAdvisor(JobObservationConfiguration.committedJobObservation(
                    beans.getBeanProvider(MeterRegistry.class)));
            var job = (Job) factory.getProxy();
            new JobObservationConfiguration().jobOutcomes().bindTo(registry);
            var metric = registry.counter("shareroom.ai.jobs.completed", "outcome", "failed");

            job.finish(null);
            assertThat(metric.count()).isZero();
            runInsideOuterTransaction(job, metric.count(), registry, false);
            assertThat(metric.count()).isZero();
            runInsideOuterTransaction(job, metric.count(), registry, true);
            assertThat(metric.count()).isEqualTo(1);
        } finally {
            registry.close();
        }
    }

    private static void runInsideOuterTransaction(Job job, double prior, MeterRegistry registry, boolean commit) {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThat(job.finish(ObservedJob.Outcome.FAILED)).isEqualTo(ObservedJob.Outcome.FAILED);
            assertThat(registry.counter("shareroom.ai.jobs.completed", "outcome", "failed").count()).isEqualTo(prior);
            var synchronizations = TransactionSynchronizationManager.getSynchronizations();
            if (commit) synchronizations.forEach(TransactionSynchronization::afterCommit);
            int status = commit ? TransactionSynchronization.STATUS_COMMITTED : TransactionSynchronization.STATUS_ROLLED_BACK;
            synchronizations.forEach(synchronization -> synchronization.afterCompletion(status));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
    }

    static class Job {
        @ObservedJob(ObservedJob.Kind.AI)
        public ObservedJob.Outcome finish(ObservedJob.Outcome result) {
            return result;
        }
    }
}
