/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

/**
 * GraphLoopRails 装配门双向测试（config-gated 路径必须证开关活，
 * 非死配置）——旧门曾硬编码 covers("write_artifact")
 * 探针：write_report 等任意其他契约会静默不挂 vetoRail。
 *
 * @since 2026-08
 */
class GraphLoopRailsGateTest {
    private static ReActAgent newAgent() {
        return new ReActAgent(AgentCard.builder().name("gate-test").build());
    }

    private static GraphLoopConfig config(VetoContract contract) {
        SubAgentExecutor noop = (userInput, subGoal) -> "done";
        return new GraphLoopConfig(contract, "rejection", null, noop, "Fork a sub-task");
    }

    @Test
    void anyNonEmptyContractMountsVetoRail() {
        // 旧实现：covers("write_artifact") 硬编码探针 → write_report 契约静默不挂载
        ReActAgent agent = newAgent();
        GraphLoopRails.RegistrationSummary summary = GraphLoopRails.registerOnto(agent,
                config(new VetoContract(Map.of("write_report", Set.of("findings", "sources", "verdict")))),
                false);

        assertThat(summary.vetoRail()).as("非空契约（任意写入工具）必须挂载 VetoRail——双向之 true 侧").isNotNull();
    }

    @Test
    void emptyContractMountsNoVetoRail() {
        ReActAgent agent = newAgent();
        GraphLoopRails.RegistrationSummary summary = GraphLoopRails.registerOnto(agent,
                config(new VetoContract(Map.of())), false);

        assertThat(summary.vetoRail()).as("空契约不挂载——双向之 false 侧（fail-open）").isNull();
    }

    @Test
    void blankWhitelistEntryCountsAsEmpty() {
        // 白名单为空集的条目 = 无契约（covers 语义一致性）
        ReActAgent agent = newAgent();
        GraphLoopRails.RegistrationSummary summary = GraphLoopRails.registerOnto(agent,
                config(new VetoContract(Map.of("write_report", Set.of()))), false);

        assertThat(summary.vetoRail()).isNull();
    }

    // ═══ R1-F6(bearing) 处置：convergence gate 双向——原只证 null 侧 ═══

    private static GraphLoopConfig configWithEvaluator(
            com.openjiuwen.agents.reactrails.loopforest.verification.ConvergenceEvaluator ev) {
        SubAgentExecutor noop = (userInput, subGoal) -> "done";
        return new GraphLoopConfig(new VetoContract(Map.of("write_report", Set.of("findings"))), "rejection", ev, noop,
                "Fork a sub-task");
    }
}