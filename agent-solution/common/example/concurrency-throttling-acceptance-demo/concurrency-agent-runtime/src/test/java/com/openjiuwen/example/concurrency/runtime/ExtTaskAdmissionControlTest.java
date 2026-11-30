/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.concurrency.TaskAdmissionControl;

import org.junit.jupiter.api.Test;

/**
 * DFX-002 单元测试补充：{@link TaskAdmissionControl} 的 0 / 负数边界语义（F-03）。
 *
 * <p>迁自上游 agent-service-adapters-agentcore-ext 模块的单元测试补充，
 * 落盘位置为本 demo 的 concurrency-agent-runtime 模块（不落上游 production 的 src/test）。
 */
class ExtTaskAdmissionControlTest {
    @Test
    void tryAcquire_alwaysFalse_whenZero() {
        // F-03: maxConcurrentTasks=0 means "reject everything" — the gate never
        // admits any task (current >= 0 is always true), so no 503 slip-through.
        TaskAdmissionControl gate = new TaskAdmissionControl(0);
        assertThat(gate.tryAcquire()).isFalse();
        assertThat(gate.tryAcquire()).isFalse();
        assertThat(gate.currentCount()).isZero();
    }

    @Test
    void tryAcquire_alwaysTrue_whenNegativeOtherThanMinusOne() {
        // F-03: any negative value (other than the -1 sentinel) is treated as
        // unlimited because tryAcquire() checks `maxConcurrentTasks < 0`.
        TaskAdmissionControl gate = new TaskAdmissionControl(-2);
        for (int i = 0; i < 100; i++) {
            assertThat(gate.tryAcquire()).isTrue();
        }
        assertThat(gate.currentCount()).isZero();
    }
}