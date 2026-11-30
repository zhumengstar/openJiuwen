/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.concurrency.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.service.adapters.agentcore.ext.concurrency.TaskAdmissionControl;
import com.openjiuwen.service.adapters.agentcore.ext.concurrency.TaskQuotaTracker;
import com.openjiuwen.service.spec.concurrency.ConcurrencyLoadSnapshot;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * DFX-002 单元测试补充：{@link TaskQuotaTracker} 的快照边界与并发一致性（F-41 / F-42 / P-04）。
 *
 * <p>迁自上游 agent-service-adapters-agentcore-ext 模块的单元测试补充，
 * 落盘位置为本 demo 的 concurrency-agent-runtime 模块（不落上游 production 的 src/test）。
 *
 * <p>已对齐 #155 修复后的语义：{@code snapshot().currentActiveTasks} 直接读
 * {@link TaskAdmissionGate#currentCount()}（权威额度占用），而非 {@code activeTasks.size()}；
 * 因此本类用例通过「tryAcquire 成功 → onAdmitted；onReleased → release」成对驱动，模拟
 * {@code A2AAgentExecutor} 的真实准入链路，而非只驱动 tracker 的任务登记。
 */
class ExtTaskQuotaTrackerTest {
    @Test
    void snapshot_unlimitedGate_stillTracksActiveTasks() {
        // F-42: unlimited gate（max=-1）不追踪额度占用（TaskAdmissionControl.-1 下
        // currentCount 恒 0），currentActiveTasks 因此为 0；但 tracker 仍通过
        // onAdmitted 记录活跃任务，tasks 列表照常返回 3 条。
        TaskAdmissionControl gate = new TaskAdmissionControl(-1);
        TaskQuotaTracker tracker = new TaskQuotaTracker(gate);
        tracker.onAdmitted("task-1", "conv-1");
        tracker.onAdmitted("task-2", "conv-2");
        tracker.onAdmitted("task-3", "conv-3");
        ConcurrencyLoadSnapshot snapshot = tracker.snapshot();
        assertThat(snapshot.getMaxConcurrentTasks()).isEqualTo(-1);
        assertThat(snapshot.getCurrentActiveTasks()).isEqualTo(0); // unlimited 不占额度
        assertThat(snapshot.getTasks()).hasSize(3);                // 任务元数据仍被追踪
    }

    @Test
    void snapshot_excludesReleasedTasks() {
        // F-41: 释放额度的任务从活跃列表消失，仅「占额度」任务保留。
        // 模拟真实链路：tryAcquire 成功 → onAdmitted；onReleased → gate.release。
        TaskAdmissionControl gate = new TaskAdmissionControl(5);
        TaskQuotaTracker tracker = new TaskQuotaTracker(gate);
        assertThat(gate.tryAcquire()).isTrue();
        tracker.onAdmitted("task-working", "conv-1");
        assertThat(gate.tryAcquire()).isTrue();
        tracker.onAdmitted("task-released", "conv-2");
        tracker.onReleased("task-released", "conv-2");
        gate.release();
        ConcurrencyLoadSnapshot snapshot = tracker.snapshot();
        assertThat(snapshot.getCurrentActiveTasks()).isEqualTo(1); // 仅 task-working 占额度
        assertThat(snapshot.getTasks()).hasSize(1);
        assertThat(snapshot.getTasks().get(0).getTaskId()).isEqualTo("task-working");
    }

    @Test
    void snapshot_concurrentAdmitRelease_isInternallyConsistent() throws Exception {
        // P-04: 高并发 admit/release 下额度生命周期必须正确收敛——无泄漏
        // （最终 currentCount==0）、过程中 currentActiveTasks 恒落在 [0, max] 区间。
        // #155 修复后 currentActiveTasks 读 gate.currentCount()，#158 修复后 release
        // fail-loud；因此不再断言 currentActiveTasks == tasks.size()（两者分属
        // 「额度计数」与「任务元数据」两个机制，子毫秒窗口内 list 可能滞后 1）。
        TaskAdmissionControl gate = new TaskAdmissionControl(200);
        TaskQuotaTracker tracker = new TaskQuotaTracker(gate);
        int tasks = 100;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(tasks);
        ExecutorService pool = new ThreadPoolExecutor(32, 32, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        AtomicBoolean violated = new AtomicBoolean(false);
        try {
            // Writer threads：tryAcquire 成功才记录，release 与 onReleased 成对。
            for (int i = 0; i < tasks; i++) {
                final int idx = i;
                pool.submit(() -> {
                    try {
                        start.await();
                        if (gate.tryAcquire()) {
                            tracker.onAdmitted("task-" + idx, "conv-" + idx);
                            tracker.onReleased("task-" + idx, "conv-" + idx);
                            gate.release();
                        }
                    } catch (InterruptedException ignored) {
                        // interrupted during shutdown — harmless
                    } finally {
                        done.countDown();
                    }
                });
            }
            // Reader threads：snapshot 高频循环，检查额度不变量（不为负、不超限）。
            for (int r = 0; r < 8; r++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int k = 0; k < 2000; k++) {
                            ConcurrencyLoadSnapshot snap = tracker.snapshot();
                            int cur = snap.getCurrentActiveTasks();
                            if (cur < 0 || cur > gate.limit()) {
                                violated.set(true);
                            }
                        }
                    } catch (InterruptedException ignored) {
                        // interrupted during shutdown — harmless
                    }
                });
            }
            start.countDown();
            assertThat(done.await(60, TimeUnit.SECONDS)).isTrue();
        } finally {
            pool.shutdownNow();
        }
        assertThat(violated.get())
                .as("snapshot must never report negative or over-limit active count").isFalse();
        // 全部释放后额度与任务表都收敛为空
        assertThat(gate.currentCount()).isZero();
        assertThat(tracker.snapshot().getTasks()).isEmpty();
    }
}