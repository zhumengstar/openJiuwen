/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.session.kvcache;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Compatibility tests for the guard decision table, mirroring Python
 * {@code tests/unit_tests/test_kv_cache_affinity_lifecycle.py} guard rules.
 */
class SessionKvCacheTaskGuardTest {
    private final SessionKvCacheTaskGuard guard = new SessionKvCacheTaskGuard();

    @Test
    void prepareWithNoHistoryAndNoInferenceIsIgnored() {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.prepare("s1", "intent-1", false, false);

        assertThat(action).isNull();
    }

    @Test
    void prepareDeduplicatesByIntentId() {
        guard.taskStarted("s1", false, false);
        guard.taskFinished("s1", true);
        SessionKvCacheTaskGuard.KvcGuardActionRequest first =
                guard.prepare("s1", "intent-1", false, false);
        SessionKvCacheTaskGuard.KvcGuardActionRequest duplicate =
                guard.prepare("s1", "intent-1", false, false);

        assertThat(first).isNotNull();
        assertThat(first.action()).isEqualTo("prefetch");
        assertThat(duplicate).isNull();
    }

    @Test
    void foregroundVisibleAloneDoesNotPrefetch() {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground("s1", "view-1", true, false, true);

        assertThat(action).isNull();
    }

    @Test
    void losingForegroundWithCompletedInferenceOffloads() {
        guard.setForeground("s1", "view-1", true, false, false);
        guard.taskFinished("s1", true);

        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground("s1", "view-1", false, false, false);

        assertThat(action).isNotNull();
        assertThat(action.action()).isEqualTo("offload");
    }

    @Test
    void losingForegroundWithoutCompletedInferenceDoesNothing() {
        guard.setForeground("s1", "view-1", true, false, true);

        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground("s1", "view-1", false, false, true);

        // has_history alone is not enough for offload: nothing worth swapping out.
        assertThat(action).isNull();
    }

    @Test
    void taskStartedFallbackPrefetchesWithHistory() {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.taskStarted("s1", false, true);

        assertThat(action).isNotNull();
        assertThat(action.action()).isEqualTo("prefetch");
    }

    @Test
    void taskFinishedSuccessThenIdleOffloads() {
        guard.taskStarted("s1", false, false);
        // No foreground view: success finish immediately offloads.
        SessionKvCacheTaskGuard.KvcGuardActionRequest immediate =
                guard.taskFinished("s1", true);
        assertThat(immediate).isNotNull();
        assertThat(immediate.action()).isEqualTo("offload");
    }

    @Test
    void foregroundBlocksupOffloadUntilViewCloses() {
        guard.taskStarted("s1", false, false);
        guard.setForeground("s1", "view-1", true, false, false);

        // Foreground view still open: finish does not offload.
        assertThat(guard.taskFinished("s1", true)).isNull();

        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground("s1", "view-1", false, false, false);

        assertThat(action).isNotNull();
        assertThat(action.action()).isEqualTo("offload");
    }

    @Test
    void failedTaskFinishDoesNotMarkInference() {
        guard.taskStarted("s1", false, false);
        guard.taskFinished("s1", false);
        guard.setForeground("s1", "view-1", true, false, false);

        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.setForeground("s1", "view-1", false, false, false);

        assertThat(action).isNull();
    }

    @Test
    void runningTasksBlockOffload() {
        guard.taskStarted("s1", false, false);
        guard.taskFinished("s1", true);
        guard.taskStarted("s1", false, false);
        guard.setForeground("s1", "view-1", true, false, false);

        SessionKvCacheTaskGuard.KvcGuardActionRequest whileRunning =
                guard.setForeground("s1", "view-1", false, false, false);
        assertThat(whileRunning).isNull();

        SessionKvCacheTaskGuard.KvcGuardActionRequest afterFinish =
                guard.taskFinished("s1", true);
        assertThat(afterFinish).isNotNull();
        assertThat(afterFinish.action()).isEqualTo("offload");
    }

    @Test
    void deleteTombstoneShortCircuitsAllActions() {
        guard.taskFinished("s1", true);
        guard.delete("s1", false);

        assertThat(guard.prepare("s1", "intent-1", false, false)).isNull();
        assertThat(guard.taskStarted("s1", false, false)).isNull();
        assertThat(guard.setForeground("s1", "view-1", false, false, false)).isNull();
    }

    @Test
    void restoreAfterFailedDeleteResumesActions() {
        guard.taskStarted("s1", false, false);
        guard.taskFinished("s1", true);
        guard.delete("s1", false);
        guard.restoreAfterFailedDelete("s1");

        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.prepare("s1", "intent-1", false, false);

        assertThat(action).isNotNull();
        assertThat(action.action()).isEqualTo("prefetch");
    }

    @Test
    void forgetDropsAllFacts() {
        guard.taskFinished("s1", true);
        guard.forget("s1");

        assertThat(guard.snapshot("s1")).isNull();
        assertThat(guard.prepare("s1", "intent-1", false, false)).isNull();
    }

    @Test
    void newAndBlankSessionIdsAreIgnored() {
        assertThat(guard.prepare("new", "i", false, false)).isNull();
        assertThat(guard.prepare("", "i", false, false)).isNull();
        assertThat(guard.prepare("  ", "i", false, false)).isNull();
        assertThat(guard.snapshot("new")).isNull();
    }

    @Test
    void hasHistoryEnablesPrefetchWithoutInference() {
        SessionKvCacheTaskGuard.KvcGuardActionRequest action =
                guard.prepare("s1", "intent-1", false, true);

        assertThat(action).isNotNull();
        assertThat(action.action()).isEqualTo("prefetch");
    }
}
