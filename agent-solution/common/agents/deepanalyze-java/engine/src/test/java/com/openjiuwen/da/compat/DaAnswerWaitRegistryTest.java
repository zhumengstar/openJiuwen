/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicReference;

/**
 * DaAnswerWaitRegistry 单测：回答完成、超时自解除、取消释放、多等待方共享。
 *
 * @since 0.1.4
 */
class DaAnswerWaitRegistryTest {
    private final DaAnswerWaitRegistry waits = new DaAnswerWaitRegistry();

    @Test
    void await_answerArrives_returnsTextWithoutTimeout() throws Exception {
        // Given：等待方在池线程中阻塞登记
        ExecutorService pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        AtomicReference<DaAnswerWaitRegistry.WaitOutcome> seen = new AtomicReference<>();
        pool.submit(() -> seen.set(waits.await("t1", 5_000L)));
        assertThat(awaitWaiting("t1")).isTrue();
        // When：回答到达
        waits.complete("t1", "选 A");
        pool.shutdown();
        // Then
        assertThat(pool.awaitTermination(5L, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get().answer()).isEqualTo("选 A");
        assertThat(seen.get().timedOut()).isFalse();
        assertThat(waits.isWaiting("t1")).isFalse();
    }

    @Test
    void await_timeout_releasesWithEmptyAnswerAndMarker() {
        // Given / When：无人回答，短超时
        DaAnswerWaitRegistry.WaitOutcome outcome = waits.await("t-slow", 100L);
        // Then：超时标记在场、回答为空、条目自解除
        assertThat(outcome.timedOut()).isTrue();
        assertThat(outcome.answer()).isEmpty();
        assertThat(waits.isWaiting("t-slow")).isFalse();
    }

    @Test
    void await_releasedByCancel_returnsEmptyAnswer() throws Exception {
        // Given：等待中
        ExecutorService pool = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        AtomicReference<DaAnswerWaitRegistry.WaitOutcome> seen = new AtomicReference<>();
        pool.submit(() -> seen.set(waits.await("t2", 5_000L)));
        assertThat(awaitWaiting("t2")).isTrue();
        // When：任务取消释放
        waits.release("t2");
        pool.shutdown();
        // Then：空串解除（TS client "" 兜底语义同源），条目移除
        assertThat(pool.awaitTermination(5L, TimeUnit.SECONDS)).isTrue();
        assertThat(seen.get().answer()).isEmpty();
        assertThat(waits.isWaiting("t2")).isFalse();
    }

    @Test
    void complete_multipleWaiters_sameAnswerBroadcast() throws Exception {
        // Given：同一 taskId 两个等待方（启动闩 + 登记窗口确保双方均已进场，
        // 注册是 await 首语句，进场后即共享同一等待）
        ExecutorService pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<>());
        AtomicReference<DaAnswerWaitRegistry.WaitOutcome> first = new AtomicReference<>();
        AtomicReference<DaAnswerWaitRegistry.WaitOutcome> second = new AtomicReference<>();
        CountDownLatch started = new CountDownLatch(2);
        pool.submit(() -> {
            started.countDown();
            first.set(waits.await("t3", 5_000L));
        });
        pool.submit(() -> {
            started.countDown();
            second.set(waits.await("t3", 5_000L));
        });
        assertThat(started.await(2L, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(200L);
        assertThat(waits.isWaiting("t3")).isTrue();
        // When
        waits.complete("t3", "同意");
        pool.shutdown();
        // Then：回答广播给全部等待方
        assertThat(pool.awaitTermination(5L, TimeUnit.SECONDS)).isTrue();
        assertThat(first.get().answer()).isEqualTo("同意");
        assertThat(second.get().answer()).isEqualTo("同意");
    }

    @Test
    void complete_unknownTask_noop() {
        // Given / When / Then：无等待方时不抛、不留条目
        waits.complete("t-unknown", "x");
        assertThat(waits.isWaiting("t-unknown")).isFalse();
    }

    private boolean awaitWaiting(final String taskId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 2_000L;
        while (!waits.isWaiting(taskId) && System.currentTimeMillis() < deadline) {
            Thread.sleep(10L);
        }
        return waits.isWaiting(taskId);
    }
}
