/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * DaTaskRegistry 单测：注册/查询/会话列表/协作式取消/惰性清扫。
 *
 * @since 0.1.1
 */
class DaTaskRegistryTest {
    private final DaTaskRegistry registry = new DaTaskRegistry(60_000L);

    @Test
    void register_thenGetAndListBySession() {
        // Given
        registry.register(new DaTaskRecord("t1", "sess-a", "general", "第一问"));
        registry.register(new DaTaskRecord("t2", "sess-a", "analysis", "第二问"));
        registry.register(new DaTaskRecord("t3", "sess-b", "general", "第三问"));
        // When / Then
        assertThat(registry.get("t1")).isPresent();
        assertThat(registry.get("nope")).isEmpty();
        assertThat(registry.listBySession("sess-a")).extracting(DaTaskRecord::getTaskId)
                .containsExactly("t1", "t2");
        assertThat(registry.listBySession("sess-c")).isEmpty();
    }

    @Test
    void requestCancel_runningTaskAccepted_terminalRejected() {
        // Given
        DaTaskRecord record = new DaTaskRecord("t1", "sess-a", "general", "问");
        registry.register(record);
        // When / Then：运行中受理
        assertThat(registry.requestCancel("t1")).isTrue();
        assertThat(record.isCancelRequested()).isTrue();
        // When / Then：不存在拒绝
        assertThat(registry.requestCancel("nope")).isFalse();
        // Given / When / Then：终态后拒绝
        record.markFinished("cancelled", null, null);
        assertThat(registry.requestCancel("t1")).isFalse();
    }

    @Test
    void register_sweepsExpiredCompletedRecords() throws Exception {
        // Given：ttl 极短
        DaTaskRegistry shortTtl = new DaTaskRegistry(1L);
        DaTaskRecord finished = new DaTaskRecord("t-old", "sess-a", "general", "旧任务");
        shortTtl.register(finished);
        finished.markFinished("completed", "输出", null);
        Thread.sleep(5L);
        // When：新注册触发惰性清扫
        shortTtl.register(new DaTaskRecord("t-new", "sess-a", "general", "新任务"));
        // Then
        assertThat(shortTtl.get("t-old")).isEmpty();
        assertThat(shortTtl.get("t-new")).isPresent();
    }

    @Test
    void claimAnswer_concurrentClaims_exactlyOneWins() throws Exception {
        // Given：待答任务
        DaTaskRecord record = new DaTaskRecord("t1", "sess-a", "general", "问");
        record.setAwaitingQuestion(true);
        // When：32 路并发认领（门闩同时放行）
        int contenders = 32;
        java.util.concurrent.CountDownLatch gate = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger wins = new java.util.concurrent.atomic.AtomicInteger();
        java.util.concurrent.ThreadPoolExecutor pool = new java.util.concurrent.ThreadPoolExecutor(contenders,
                contenders, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>());
        try {
            List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int index = 0; index < contenders; index++) {
                futures.add(pool.submit(() -> {
                    try {
                        gate.await();
                    } catch (InterruptedException failure) {
                        throw new IllegalStateException("gate wait interrupted", failure);
                    }
                    if (record.claimAnswer()) {
                        wins.incrementAndGet();
                    }
                }));
            }
            gate.countDown();
            for (java.util.concurrent.Future<?> future : futures) {
                future.get(10L, java.util.concurrent.TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdown();
        }
        // Then：恰好一个认领成功，且待答标记已清
        assertThat(wins.get()).isEqualTo(1);
        assertThat(record.isAwaitingQuestion()).isFalse();
    }
}
