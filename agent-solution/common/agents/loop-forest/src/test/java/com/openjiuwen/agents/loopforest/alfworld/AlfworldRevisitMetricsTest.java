/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import java.util.List;

/**
 * RevisitBench 指标纯函数锁定（离线脚本同口径——与 AgentErrorBench
 * 量化数字直接可比）。
 *
 * @since 2026-09
 */
class AlfworldRevisitMetricsTest {
    @Test
    void revisitRateMatchesOfflineScriptSemantics() {
        assertThat(AlfworldRevisitE2eTest.revisitRate(List.of()))
                .isZero();
        assertThat(AlfworldRevisitE2eTest.revisitRate(
                List.of("A", "B", "A", "C", "A")))
                .as("5 步 3 个不同观测 → 重访率 2/5")
                .isEqualTo(0.4);
        assertThat(AlfworldRevisitE2eTest.revisitRate(
                List.of("A", "B", "C")))
                .as("无重访 → 0").isZero();
    }

    @Test
    void wastedRateAnchorsOnPrecedingObservation() {
        // 乒乓环：go a→A, go b→B, go a→A, go b→B
        // 决策锚对：(A,go b)@步2 / (B,go a)@步3 / (A,go b)@步4——仅步4 重复
        List<String> actions = List.of("go a", "go b", "go a", "go b");
        List<String> obs = List.of("A", "B", "A", "B");
        assertThat(AlfworldRevisitE2eTest.wastedRate(actions, obs))
                .as("乒乓环第二圈：第四步的（前观测,动作）对重复 → 1/4")
                .isEqualTo(0.25);
        assertThat(AlfworldRevisitE2eTest.wastedRate(List.of(), List.of()))
                .isZero();
        // 同观测连续同动作（Nothing happens. 循环）：第二跳为对首次出现，
        // 第三跳起计浪费（与离线脚本 c-1 语义一致）
        assertThat(AlfworldRevisitE2eTest.wastedRate(
                List.of("look", "look", "look"),
                List.of("Nothing happens.", "Nothing happens.",
                        "Nothing happens.")))
                .as("原地循环 3 步 1 浪费")
                .isEqualTo(0.3333333333333333);
    }

    @Test
    void infraFailureClassification() {
        // B7 修复后三参判定：attempts>0 && steps==0 && errors==attempts
        // （旧版两参在 steps=0 全错局恒 false——桥死时 steps 不递增）
        assertThat(AlfworldRevisitE2eTest.isInfraFailure(0, 0, 0))
                .as("零尝试=非 infra").isFalse();
        assertThat(AlfworldRevisitE2eTest.isInfraFailure(10, 0, 10))
                .as("全错=基础设施失败（10 尝试 0 成功 10 错）").isTrue();
        assertThat(AlfworldRevisitE2eTest.isInfraFailure(8, 5, 3))
                .as("部分错误仍是行为数据").isFalse();
        assertThat(AlfworldRevisitE2eTest.isInfraFailure(5, 5, 0))
                .as("全成功=非 infra").isFalse();
    }
}