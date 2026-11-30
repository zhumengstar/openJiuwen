/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * DaTaskEventBuffer 单测：seq/id 形态、续传三态、容量逐出、完成后保留与订阅。
 *
 * @since 0.1.1
 */
class DaTaskEventBufferTest {
    private final DaTaskEventBuffer buffer = new DaTaskEventBuffer(5, 60_000L);

    @AfterEach
    void tearDown() {
        buffer.destroy();
    }

    @Test
    void push_assignsMonotonicSeqAndTaskScopedId() {
        // Given / When
        String first = buffer.push("t1", "start", "d1");
        String second = buffer.push("t1", "content_delta", "d2");
        String other = buffer.push("t2", "start", "d3");
        // Then
        assertThat(first).isEqualTo("t1-1");
        assertThat(second).isEqualTo("t1-2");
        assertThat(other).isEqualTo("t2-1");
    }

    @Test
    void getEventsSince_nullLastEventId_returnsAll() {
        // Given
        buffer.push("t1", "start", "a");
        buffer.push("t1", "done", "b");
        // When / Then
        assertThat(buffer.getEventsSince("t1", null)).hasSize(2);
        assertThat(buffer.getEventsSince("unknown", null)).isEmpty();
    }

    @Test
    void getEventsSince_knownId_returnsSuffix() {
        // Given
        buffer.push("t1", "start", "a");
        buffer.push("t1", "content_delta", "b");
        buffer.push("t1", "done", "c");
        // When / Then：命中返回其后切片
        assertThat(buffer.getEventsSince("t1", "t1-1")).extracting(DaEventEnvelope::event)
                .containsExactly("content_delta", "done");
    }

    @Test
    void getEventsSince_unknownId_returnsAllForClientDedup() {
        // Given
        buffer.push("t1", "start", "a");
        // When / Then：未知 id（被逐出或重启）全量重放
        assertThat(buffer.getEventsSince("t1", "t1-99")).hasSize(1);
    }

    @Test
    void push_overCapacity_evictsDeltaFirstButKeepsProtected() {
        // Given：容量 5，受保护事件穿插在 delta 之间
        buffer.push("t1", "start", "s");                       // seq1
        buffer.push("t1", "content_delta", "d1");              // seq2（最老 delta，先逐出）
        buffer.push("t1", "complete", "c");                    // seq3（受保护）
        buffer.push("t1", "thinking_delta", "d2");             // seq4
        buffer.push("t1", "done", "fin");                      // seq5（受保护）
        // When：第 6 条触发逐出
        buffer.push("t1", "content_delta", "d3");              // seq6
        // Then：最老 delta(seq2) 被逐出，start 与受保护事件保留
        List<DaEventEnvelope> events = buffer.getEventsSince("t1", null);
        assertThat(events).hasSize(5);
        assertThat(events).extracting(DaEventEnvelope::event)
                .containsExactly("start", "complete", "thinking_delta", "done", "content_delta");
    }

    @Test
    void push_overCapacityWithOnlyProtected_evictsOldest() {
        // Given：容量 5，全部受保护
        for (int index = 0; index < 5; index++) {
            buffer.push("t1", "complete", "c" + index);
        }
        // When
        buffer.push("t1", "complete", "c5");
        // Then：兜底逐出最老
        assertThat(buffer.getEventsSince("t1", null)).hasSize(5);
        assertThat(buffer.getEventsSince("t1", null).get(0).data()).isEqualTo("c1");
    }

    @Test
    void subscriber_receivesEventsInOrderAndStopsAfterClose() {
        // Given
        List<String> received = new ArrayList<>();
        DaTaskEventBuffer.Subscription subscription = buffer.subscribe("t1",
                envelope -> received.add(envelope.event()));
        // When
        buffer.push("t1", "start", "a");
        buffer.push("t1", "done", "b");
        subscription.close();
        buffer.push("t1", "late", "c");
        // Then
        assertThat(received).containsExactly("start", "done");
    }

    @Test
    void markCompleted_andGc_evictsAfterTtl() {
        // Given：ttl 60 秒
        buffer.push("t1", "done", "b");
        buffer.markCompleted("t1");
        assertThat(buffer.isCompleted("t1")).isTrue();
        // When：直接调 gc（未到 ttl 不清）
        buffer.gc();
        assertThat(buffer.has("t1")).isTrue();
    }

    @Test
    void reopen_clearsCompletionAndContinuesSeq() {
        // Given：任务完成（含 done）
        buffer.push("t1", "start", "a");
        buffer.push("t1", "done", "b");
        buffer.markCompleted("t1");
        assertThat(buffer.isCompleted("t1")).isTrue();
        // When：中断回答续跑重开
        buffer.reopen("t1");
        // Then：完成标记清除、seq 单调续（不打回 1）、gc 不再清
        assertThat(buffer.isCompleted("t1")).isFalse();
        String continuedId = buffer.push("t1", "content_delta", "c");
        assertThat(continuedId).isEqualTo("t1-3");
        buffer.gc();
        assertThat(buffer.has("t1")).isTrue();
    }

    @Test
    void gc_expiredCompletedBuffer_removed() throws InterruptedException {
        // Given：ttl 为 0 的缓冲（立即过期）
        DaTaskEventBuffer shortLived = new DaTaskEventBuffer(10, 0L);
        try {
            shortLived.push("t1", "done", "b");
            shortLived.markCompleted("t1");
            // When：越过同毫秒边界后 gc
            Thread.sleep(5L);
            shortLived.gc();
            // Then
            assertThat(shortLived.has("t1")).isFalse();
        } finally {
            shortLived.destroy();
        }
    }

    @Test
    void ownerBinding_matchesCreatorAndRejectsOthers() {
        // Given：创建时绑定属主
        buffer.push("t1", "start", "a");
        buffer.bindOwner("t1", "sess-1");
        // When / Then：属主匹配放行、他者拒绝、空键拒绝
        assertThat(buffer.isOwner("t1", "sess-1")).isTrue();
        assertThat(buffer.isOwner("t1", "sess-2")).isFalse();
        assertThat(buffer.isOwner("t1", null)).isFalse();
        assertThat(buffer.isOwner("unknown", "sess-1")).isFalse();
    }

    @Test
    void ownerBinding_blankKeyIgnoredAndFirstBindWins() {
        // Given
        buffer.bindOwner("t1", "  ");
        buffer.bindOwner("t1", "sess-1");
        buffer.bindOwner("t1", "sess-2");
        // When / Then：空白键不绑定，首次绑定生效不被覆盖
        assertThat(buffer.isOwner("t1", "sess-1")).isTrue();
        assertThat(buffer.isOwner("t1", "sess-2")).isFalse();
    }
}
