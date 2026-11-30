/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.loopforest.alfworld;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

/**
 * {@link FrontierProjector} 纯函数锁定——容器提取/frontier 差集/
 * spaceRatio 自由度/memoView 呈现。
 *
 * @since 2026-09
 */
class FrontierProjectorTest {
    private static final String INIT_OBS =
            "-= Welcome to TextWorld, ALFRED! =-\n\n"
            + "You are in the middle of a room. Looking quickly around you, "
            + "you see a cabinet 18, a cabinet 17, a countertop 4, a drawer 7, "
            + "a fridge 1, a microwave 1, a shelf 6, a sinkbasin 1.";

    @Test
    void extractsReceptacleInstancesFromInitialObs() {
        assertThat(FrontierProjector.receptaclesOf(INIT_OBS))
                .containsExactlyInAnyOrder("cabinet 18", "cabinet 17",
                        "countertop 4", "drawer 7", "fridge 1",
                        "microwave 1", "shelf 6", "sinkbasin 1");
    }

    @Test
    void ignoresNonReceptacleWords() {
        assertThat(FrontierProjector.receptaclesOf(
                "You are in the middle of a room. You see nothing."))
                .isEmpty();
        assertThat(FrontierProjector.receptaclesOf(null)).isEmpty();
    }

    @Test
    void frontierShrinksAsObsRecorded() {
        FrontierProjector fp = new FrontierProjector(INIT_OBS);
        assertThat(fp.frontier()).hasSize(8);
        fp.recordObs("You arrive at drawer 3. The drawer 3 is closed.");
        // R5 实例级：drawer 3 已访问但 drawer 7 未——drawer 7 仍在 frontier
        assertThat(fp.frontier())
                .as("实例级：drawer 3 移除，drawer 7 保留")
                .hasSize(8)
                .doesNotContain("drawer 3")
                .contains("drawer 7");
        fp.recordObs("You open the fridge 1. In it you see nothing.");
        assertThat(fp.frontier())
                .as("fridge 1（唯一实例）移除")
                .hasSize(7)
                .doesNotContain("fridge 1");
        assertThat(fp.spaceRatio()).isEqualTo(0.875);
    }

    @Test
    void memoViewListsUnvisitedReceptacles() {
        FrontierProjector fp = new FrontierProjector(INIT_OBS);
        fp.recordObs("You arrive at cabinet 2.");
        String view = fp.memoView();
        assertThat(view)
                .startsWith("还可探索: ")
                .contains("drawer 7")
                .contains("fridge 1")
                .doesNotContain("cabinet 2");
    }

    @Test
    void memoViewEmptyWhenFullyCovered() {
        FrontierProjector fp = new FrontierProjector(
                "you see a desk 1 and a chair 1.");
        fp.recordObs("You arrive at desk 1.");
        fp.recordObs("You arrive at chair 1.");
        assertThat(fp.frontier()).isEmpty();
        assertThat(fp.memoView()).isEmpty();
        assertThat(fp.spaceRatio()).isZero();
    }

    @Test
    void railMemoIncludesFrontierViewOnRejection() {
        WorldSignatureRail rail = new WorldSignatureRail("t");
        rail.initialize("Your task is to: find the bowl.\n"
                + "you see a cabinet 1, a drawer 1, a fridge 1.");
        // 从 INIT 状态试过 look（stationary：观测不变建立决策锚）
        rail.afterToolCall(ctx(act("look",
                java.util.Map.of("obs", "Nothing happens."))));
        rail.afterToolCall(ctx(act("look",
                java.util.Map.of("obs", "Nothing happens."))));
        // 重复触发拒绝 → 备忘含 frontier 视图
        var ti = act("look", null);
        rail.beforeToolCall(ctx(ti));
        Object result = ti.getToolResult();
        assertThat(result).isInstanceOf(java.util.Map.class);
        assertThat(String.valueOf(((java.util.Map<?, ?>) result).get("memo")))
                .contains("还可探索")
                .contains("cabinet").contains("drawer").contains("fridge");
    }

    private static com.openjiuwen.core.singleagent.rail.AgentCallbackContext ctx(
            final com.openjiuwen.core.singleagent.rail.ToolCallInputs ti) {
        return com.openjiuwen.core.singleagent.rail.AgentCallbackContext.builder()
                .agent(new Object()).inputs(ti)
                .extra(new HashMap<>()).build();
    }

    private static com.openjiuwen.core.singleagent.rail.ToolCallInputs act(
            final String action, final Object result) {
        ToolCallInputs fixtureTool = new ToolCallInputs();
        fixtureTool.setToolName("env_act");
        fixtureTool.setToolArgs(Map.of("action", action));
        fixtureTool.setToolResult(result);
        return fixtureTool;
    }
}