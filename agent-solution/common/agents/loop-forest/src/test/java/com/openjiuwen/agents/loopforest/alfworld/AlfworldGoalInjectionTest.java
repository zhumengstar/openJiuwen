/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * v5.3 任务行提取锁定（WorldSignatureRail.extractTaskLine 纯函数）。
 * v5.2-G 的 goalInjection 已移除（always-on 注入帮10扰10净零——
 * 改为 rail 备忘内事件触发）。
 *
 * @since 2026-09
 */
class AlfworldGoalInjectionTest {
    @Test
    void extractsTaskLineFromInitialObs() {
        assertThat(WorldSignatureRail.extractTaskLine(
                "Your task is to: examine the bowl with the desklamp.\nYou see: X"))
                .isEqualTo("examine the bowl with the desklamp.");
    }

    @Test
    void returnsEmptyWhenNoTaskLine() {
        assertThat(WorldSignatureRail.extractTaskLine(
                "You are in the middle of a room."))
                .isEmpty();
    }

    @Test
    void handlesMultilineAfterTask() {
        assertThat(WorldSignatureRail.extractTaskLine(
                "Welcome!\nYour task is to: put a spraybottle in cabinet.\nYou see: X"))
                .isEqualTo("put a spraybottle in cabinet.");
    }

    @Test
    void handlesTaskAtEndOfString() {
        assertThat(WorldSignatureRail.extractTaskLine(
                "Your task is to: look at vase under the desklamp."))
                .isEqualTo("look at vase under the desklamp.");
    }

    @Test
    void railMemoIncludesTaskAndGuidance() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize("Your task is to: examine the bowl.\nYou see: desk 1.");
        // 两次 act 建立决策锚（第一次→新状态，第二次→从新状态重复）
        rail.afterToolCall(ReportRailsTestHelper.ctx(
                ReportRailsTestHelper.act("look",
                        java.util.Map.of("obs", "Nothing happens."))));
        rail.afterToolCall(ReportRailsTestHelper.ctx(
                ReportRailsTestHelper.act("look",
                        java.util.Map.of("obs", "Nothing happens."))));
        // 从同状态重复 → 触发拒绝 → 备忘含任务+指导
        ToolCallInputs ti = ReportRailsTestHelper.act("look", null);
        rail.beforeToolCall(ReportRailsTestHelper.ctx(ti));
        Object result = ti.getToolResult();
        assertThat(result).isInstanceOf(Map.class);
        String memo = String.valueOf(((Map<?, ?>) result).get("memo"));
        assertThat(memo).contains("examine the bowl")
                .contains("建议")
                .contains("换一个不同的动作");
    }

    /** 测试辅助（最简 ToolCallInputs 构造）。 */
    static final class ReportRailsTestHelper {
        static ToolCallInputs act(final String action, final Object result) {
            ToolCallInputs fixtureTool = new ToolCallInputs();
            fixtureTool.setToolName("env_act");
            fixtureTool.setToolArgs(Map.of("action", action));
            fixtureTool.setToolResult(result);
            return fixtureTool;
        }

        static AgentCallbackContext ctx(final ToolCallInputs inputs) {
            return AgentCallbackContext.builder()
                    .agent(new Object()).inputs(inputs)
                    .extra(new HashMap<>()).build();
        }
    }
}