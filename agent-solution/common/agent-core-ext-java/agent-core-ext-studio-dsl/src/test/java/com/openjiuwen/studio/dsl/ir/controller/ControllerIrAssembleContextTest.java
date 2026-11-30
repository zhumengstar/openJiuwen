/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * ControllerIrAssembleContext 构建器测试（FEAT-031 §7）：默认值、显式覆盖值，以及非法
 * maxDepth / parallelism 的拒绝。
 *
 * @since 0.1.2
 */
class ControllerIrAssembleContextTest {
    @Test
    void defaultsApplied() {
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .build();
        assertThat(ctx.maxDepth()).isEqualTo(64);
        assertThat(ctx.parallelism()).isEqualTo(1);
        assertThat(ctx.modelMapping()).isNull();
        assertThat(ctx.irSource()).isNull();
        assertThat(ctx.rootIrPath()).isNull();
    }

    @Test
    void overridesApplied() {
        ControllerIrSource source = new ControllerIrSource.MapControllerIrSource(java.util.Map.of());
        ControllerIrAssembleContext ctx = ControllerIrAssembleContext.builder()
                .rootIrPath("ir/root.json")
                .irSource(source)
                .maxDepth(32)
                .parallelism(2)
                .build();
        assertThat(ctx.rootIrPath()).isEqualTo("ir/root.json");
        assertThat(ctx.irSource()).isSameAs(source);
        assertThat(ctx.maxDepth()).isEqualTo(32);
        assertThat(ctx.parallelism()).isEqualTo(2);
    }

    @Test
    void illegalDepthAndParallelismRejected() {
        assertThatThrownBy(() -> ControllerIrAssembleContext.builder()
                .maxDepth(0).build())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ControllerIrAssembleContext.builder()
                .parallelism(0).build())
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void resultRecordRoundTrip() {
        ControllerIrAssembleResult result = new ControllerIrAssembleResult(
                null, "root-agent", 3, List.of("root", "root->child"), null);
        assertThat(result.rootAgentId()).isEqualTo("root-agent");
        assertThat(result.agentCount()).isEqualTo(3);
        assertThat(result.referencePaths()).containsExactly("root", "root->child");
    }
}
