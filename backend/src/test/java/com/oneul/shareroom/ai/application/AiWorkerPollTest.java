package com.oneul.shareroom.ai.application;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AiWorkerPollTest {
    @Test
    void wakingAnIdleWorkerStillRequiresTheOriginalLeaseProbe() {
        var jobs = mock(AiJobs.class);
        var worker = new AiWorker(jobs, null, null, null);
        worker.observeQueue(false, System.nanoTime());
        worker.poll();
        verify(jobs, never()).hasClaimable();

        worker.observeQueue(true, System.nanoTime());
        verify(jobs, timeout(5000)).hasClaimable();
        verify(jobs, never()).claim();
    }

    @Test
    void pausedWorkerIgnoresBothSignalsAndItsOwnTimer() {
        var jobs = mock(AiJobs.class);
        when(jobs.paused()).thenReturn(true);
        var worker = new AiWorker(jobs, null, null, null);
        assertThat(worker.pollingEnabled()).isFalse();
        worker.observeQueue(false, System.nanoTime());
        worker.observeQueue(true, System.nanoTime());
        worker.poll();
        verify(jobs, never()).hasClaimable();
        verify(jobs, never()).claim();
    }
}
