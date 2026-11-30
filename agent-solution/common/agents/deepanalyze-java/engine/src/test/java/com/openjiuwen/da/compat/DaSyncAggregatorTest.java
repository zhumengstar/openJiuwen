/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.compat;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

/**
 * DaSyncAggregator 单测：complete/turn/turn_usage/done 聚合与失败终态。
 *
 * @since 0.1.1
 */
class DaSyncAggregatorTest {
    private final DaSyncAggregator aggregator = new DaSyncAggregator();

    @Test
    void aggregate_completedRun_collectsOutputTurnsUsageAndToolCalls() {
        // Given / When
        aggregator.accept(new DaEventEnvelope("t-1", "turn", Map.of("turn", 0, "taskId", "t"), 1L, 0L));
        aggregator.accept(new DaEventEnvelope("t-2", "turn_usage",
                Map.of("taskId", "t", "turn", 0, "usage", Map.of("input_tokens", 10, "output_tokens", 5)), 2L, 0L));
        aggregator.accept(new DaEventEnvelope("t-3", "turn_usage",
                Map.of("taskId", "t", "turn", 1, "usage", Map.of("input_tokens", 4, "output_tokens", 2)), 3L, 0L));
        aggregator.accept(new DaEventEnvelope("t-4", "complete",
                Map.of("taskId", "t", "output", "答案", "toolCalls", List.of(Map.of("id", "tc-1"))), 4L, 0L));
        aggregator.accept(new DaEventEnvelope("t-5", "done",
                Map.of("taskId", "t", "status", "completed", "output", "答案"), 5L, 0L));
        // Then
        assertThat(aggregator.isTerminal()).isTrue();
        assertThat(aggregator.isFailed()).isFalse();
        assertThat(aggregator.getOutput()).isEqualTo("答案");
        assertThat(aggregator.getTurnsUsed()).isEqualTo(1);
        assertThat(aggregator.getToolCalls()).hasSize(1);
        assertThat(aggregator.getUsage()).containsEntry("input_tokens", 14L)
                .containsEntry("output_tokens", 7L).containsEntry("total_tokens", 21L);
    }

    @Test
    void aggregate_failedDone_marksFailedWithError() {
        // Given / When
        aggregator.accept(new DaEventEnvelope("t-1", "done",
                Map.of("taskId", "t", "status", "failed", "error", "boom"), 1L, 0L));
        // Then
        assertThat(aggregator.isTerminal()).isTrue();
        assertThat(aggregator.isFailed()).isTrue();
        assertThat(aggregator.getError()).isEqualTo("boom");
        assertThat(aggregator.getCode()).isEmpty();
    }

    @Test
    void aggregate_errorEnvelope_capturesCodeOnce() {
        // Given / When：error 事件信封携带 DaErrorCodes 派生的 code（同步口直接取用，不再二次派生）
        aggregator.accept(new DaEventEnvelope("t-1", "error",
                Map.of("taskId", "t", "error", "Conversation busy", "code", DaErrorCodes.BUSY), 1L, 0L));
        aggregator.accept(new DaEventEnvelope("t-2", "done",
                Map.of("taskId", "t", "status", "failed", "error", "Conversation busy"), 2L, 0L));
        // Then
        assertThat(aggregator.isFailed()).isTrue();
        assertThat(aggregator.getCode()).isEqualTo(DaErrorCodes.BUSY);
        assertThat(aggregator.getError()).isEqualTo("Conversation busy");
    }
}
