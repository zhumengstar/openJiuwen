/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.agentcore.ext.middleware.trajectory.store;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * AsyncTrajectoryWriter 的单元测试：批量刷写、背压丢弃、任务失败隔离、关闭排干。
 */
class AsyncTrajectoryWriterTest {
    @Test
    @Timeout(10)
    void hostedCloseUsesRemainingBudgetAndBeanDestructionDoesNotWaitAgain() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var exited = new CountDownLatch(1);
        var interruption = new AtomicReference<InterruptedException>();
        var writer = new AsyncTrajectoryWriter(10, 20);
        writer.start();
        writer.submit(() -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException failure) {
                // Report an unexpected interruption to the test thread.
                interruption.set(failure);
            } finally {
                exited.countDown();
            }
        });
        try {
            assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            writer.close(25L);
            writer.close();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isLessThan(1000L);
            // The wait is bounded; an in-flight Redis write is not forcibly terminated.
            assertThat(exited.getCount()).isEqualTo(1);
            writer.submit(() -> { });
            assertThat(writer.getDroppedCount()).isEqualTo(1);
        } finally {
            release.countDown();
            assertThat(exited.await(2, TimeUnit.SECONDS)).isTrue();
            writer.close();
            assertThat(interruption.get()).as("in-flight write must not be interrupted").isNull();
        }
    }

    @Test
    void flushesSubmittedTasksInBackground() {
        AtomicInteger executed = new AtomicInteger();
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20)) {
            writer.start();
            for (int i = 0; i < 5; i++) {
                writer.submit(executed::incrementAndGet);
            }
            waitUntil(() -> executed.get() == 5);
            assertThat(writer.getDroppedCount()).isZero();
        }
    }

    @Test
    void dropsWhenQueueFullWithoutBlockingCaller() {
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(2, 60_000)) {
            // 未 start 时允许入队（有界），塞满后的第 3 个即丢弃
            writer.submit(() -> { });
            writer.submit(() -> { });
            long start = System.nanoTime();
            writer.submit(() -> { });
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertThat(elapsedMs).isLessThan(1000);
            assertThat(writer.getDroppedCount()).isEqualTo(1);
        }
    }

    @Test
    void taskFailureIsCountedAndBatchContinues() {
        AtomicInteger executed = new AtomicInteger();
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20)) {
            writer.start();
            writer.submit(() -> {
                throw new IllegalStateException("redis down");
            });
            writer.submit(executed::incrementAndGet);
            waitUntil(() -> executed.get() == 1);
            waitUntil(() -> writer.getFailedCount() == 1);
        }
    }

    @Test
    void jedisFailureIsCountedAndBatchContinues() {
        AtomicInteger executed = new AtomicInteger();
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20)) {
            writer.start();
            writer.submit(() -> {
                throw new redis.clients.jedis.exceptions.JedisException("redis down");
            });
            writer.submit(executed::incrementAndGet);
            waitUntil(() -> executed.get() == 1);
            waitUntil(() -> writer.getFailedCount() == 1);
        }
    }

    @Test
    void threadDeathRecoversAfterBackoffInsteadOfStayingDead() throws InterruptedException {
        AtomicInteger probe = new AtomicInteger();
        var firstFailure = new CountDownLatch(1);
        var secondFailure = new CountDownLatch(1);
        // 退避 100ms：第二次死亡落在窗口内——旧实现此时永久停写，现实现调度恢复；
        // 恢复链路为线程死亡→调度→重启→刷写，重负载 reactor 下用宽超时吸收抖动
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20, 100L)) {
            writer.start();
            writer.submit(() -> {
                firstFailure.countDown();
                throw new NullPointerException("boom-1");
            });
            // Submit the recovery probe after the failed batch has already been drained.
            // An uncaught failure does not replay the remaining tasks from that batch.
            assertThat(firstFailure.await(5, TimeUnit.SECONDS)).isTrue();
            writer.submit(probe::incrementAndGet);
            waitUntil(() -> probe.get() == 1, 30_000L);
            writer.submit(() -> {
                secondFailure.countDown();
                throw new NullPointerException("boom-2");
            });
            assertThat(secondFailure.await(5, TimeUnit.SECONDS)).isTrue();
            writer.submit(probe::incrementAndGet);
            waitUntil(() -> probe.get() == 2, 30_000L);
        }
    }

    @Test
    void closedWriterCannotRestart() {
        AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20);
        writer.close();
        writer.start();
        writer.submit(() -> { });
        assertThat(writer.getDroppedCount()).isEqualTo(1);
    }

    @Test
    void closeDrainsRemainingQueue() throws Exception {
        AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 60_000);
        AtomicInteger executed = new AtomicInteger();
        writer.submit(executed::incrementAndGet);
        writer.submit(executed::incrementAndGet);
        writer.close();
        assertThat(executed.get()).isEqualTo(2);
    }

    @Test
    void queuedBeforeStartIsFlushedAfterStart() {
        AtomicInteger executed = new AtomicInteger();
        try (AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20)) {
            writer.submit(executed::incrementAndGet);
            writer.start();
            waitUntil(() -> executed.get() == 1);
        }
    }

    @Test
    void submitAfterCloseIsDropped() {
        AsyncTrajectoryWriter writer = new AsyncTrajectoryWriter(100, 20);
        writer.close();
        writer.submit(() -> { });
        assertThat(writer.getDroppedCount()).isEqualTo(1);
    }

    private static void waitUntil(BooleanSupplier condition) {
        waitUntil(condition, 3000L);
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                return;
            }
        }
        throw new AssertionError("condition not met within " + timeoutMs + "ms");
    }
}
