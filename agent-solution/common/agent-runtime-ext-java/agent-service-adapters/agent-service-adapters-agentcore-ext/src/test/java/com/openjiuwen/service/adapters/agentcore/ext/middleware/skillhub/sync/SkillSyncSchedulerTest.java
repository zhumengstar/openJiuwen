/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.skillhub.sync;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The next round is armed after completion, a conflicting poll trigger is dropped instead of
 * queued, and a failed round keeps the recovery cadence.
 *
 * @since 2026-10-23
 */
class SkillSyncSchedulerTest {
    @Test
    void successfulStartupWithPollingOffHasNoFurtherTrigger() throws Exception {
        var service = mock(SkillSyncService.class);
        when(service.initialTargetSatisfied()).thenReturn(true);
        var properties = new SkillSyncProperties();
        properties.setPollInitialDelay(Duration.ZERO);
        try (var scheduler = new SkillSyncScheduler(service, properties, new HubRequestBackoff())) {
            scheduler.completed(null);
            Thread.sleep(30);
            verify(service, never()).requestSync(any());
        }
    }

    @Test
    void completionReplacesTimerAndPollConflictQueuesNothing() throws Exception {
        var service = mock(SkillSyncService.class);
        when(service.initialTargetSatisfied()).thenReturn(true);
        var properties = new SkillSyncProperties();
        properties.setPollEnabled(true);
        properties.setPollInitialDelay(Duration.ofMillis(40));
        properties.setPollInterval(Duration.ofMillis(40));
        properties.setPollJitter(0);
        var triggered = new CountDownLatch(1);
        when(service.requestSync(SkillSyncService.TriggerSource.POLL)).thenAnswer(invocation -> {
            triggered.countDown();
            return new SkillSyncService.RequestResult(409, "running", "instance", "RUNNING", null, 0, "");
        });
        try (var scheduler = new SkillSyncScheduler(service, properties, new HubRequestBackoff())) {
            scheduler.completed(null);
            scheduler.completed(null);
            scheduler.completed(null);
            assertThat(triggered.await(2, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(80);
            verify(service, times(1)).requestSync(SkillSyncService.TriggerSource.POLL);
        }
    }

    @Test
    void startupFailureRecoversWithPollingOffAndStopsAfterTargetSatisfied() throws Exception {
        var service = mock(SkillSyncService.class);
        when(service.initialTargetSatisfied()).thenReturn(false);
        var triggered = new CountDownLatch(1);
        when(service.requestSync(SkillSyncService.TriggerSource.RECOVERY)).thenAnswer(invocation -> {
            triggered.countDown();
            return new SkillSyncService.RequestResult(202, "recovery", "instance", "RUNNING", null, 0, "");
        });
        try (var scheduler = new SkillSyncScheduler(service, new SkillSyncProperties(), new HubRequestBackoff(), 1)) {
            scheduler.completed(null);
            assertThat(triggered.await(3, TimeUnit.SECONDS)).isTrue();
            when(service.initialTargetSatisfied()).thenReturn(true);
            scheduler.completed(null);
            verify(service, times(1)).requestSync(SkillSyncService.TriggerSource.RECOVERY);
            verify(service, never()).requestSync(SkillSyncService.TriggerSource.POLL);
        }
    }

    @Test
    void recoveryDelayStartsAtThirtySecondsAndAppliesJitter() {
        assertThat(SkillSyncScheduler.recoveryDelay(30, 0)).isEqualTo(Duration.ofSeconds(30));

        Duration jittered = SkillSyncScheduler.recoveryDelay(30, .2);

        assertThat(jittered.toMillis()).isBetween(30_000L, 36_000L);
    }
}
