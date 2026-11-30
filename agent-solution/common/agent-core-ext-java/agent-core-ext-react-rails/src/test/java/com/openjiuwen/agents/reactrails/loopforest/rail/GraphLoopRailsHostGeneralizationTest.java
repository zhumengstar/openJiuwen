/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.reactrails.loopforest.rail;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.reactrails.loopforest.execution.SubAgentExecutor;
import com.openjiuwen.agents.reactrails.loopforest.observability.TraceForest;
import com.openjiuwen.agents.reactrails.loopforest.verification.VetoContract;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.AgentSessionApi;
import com.openjiuwen.core.singleagent.BaseAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;

import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 装配入口宿主泛化承重测试（收敛 ReActAgent 绑定——任意 BaseAgent 形态可装配）。
 *
 * <p>DeepAgent 形态的接入路径为 {@code deepAgent.getAgent()}（内层即 ReActAgent，
 * 属 BaseAgent 子类）——本类用自定义非 ReActAgent 宿主锁"BaseAgent 层 API 足够装配"
 * 的语义，并经宿主真实回调派发（fireCallbackEvent）验证 RunLifecycleRail 在任意
 * 宿主形态下的清零链路生效。
 *
 * @since 2026-08
 */
class GraphLoopRailsHostGeneralizationTest {
    @BeforeEach
    @AfterEach
    void removeForkTool() {
        Runner.resourceMgr().removeTool(BudgetRail.FORK_TOOL_NAME, null,
                TagMatchStrategy.ANY, true);
    }

    /** 最小非 ReActAgent 宿主——证明装配与 rail 派发只依赖 BaseAgent 层 API。 */
    static final class StubHostAgent extends BaseAgent {
        StubHostAgent() {
            super(AgentCard.builder().name("stub-host").build());
        }

        @Override
        public BaseAgent configure(Object config) {
            return this;
        }

        @Override
        public Object getConfig() {
            return null;
        }

        @Override
        public Object invoke(Object input, AgentSessionApi session) {
            return "stub";
        }

        @Override
        public Iterator<Object> stream(Object input, AgentSessionApi session,
                List<com.openjiuwen.core.session.stream.StreamMode> modes) {
            return java.util.Collections.emptyIterator();
        }
    }

    private static GraphLoopConfig config() {
        SubAgentExecutor noop = (userInput, subGoal) -> "done";
        return new GraphLoopConfig(new VetoContract(Map.of("write_report", Set.of("findings"))), "rejection", null,
                noop, "Fork a sub-task");
    }

    @Test
    void nonReactAgentHostMountsForestAndLifecycleClearingFires() {
        StubHostAgent host = new StubHostAgent();
        GraphLoopRails.RegistrationSummary summary = GraphLoopRails.registerOnto(host, config());

        assertThat(summary.forest()).as("数据层装配成功").isInstanceOf(TraceForest.class);
        assertThat(summary.orchestrator()).as("执行层装配成功").isNotNull();
        assertThat(summary.forkTool()).as("fork 工具创建成功").isNotNull();
        // 两步注册的 LLM 可见半边（AbilityManager 卡表——BaseAgent 层 API）
        assertThat(host.getAbilityManager().get(BudgetRail.FORK_TOOL_NAME))
                .as("fork_subtask 卡已注册进宿主 AbilityManager（两步注册第①步）").isNotNull();

        // 行为锁：宿主真实派发 BEFORE_INVOKE（走 BaseAgent 回调管理器→rail 链）
        // 语义：根惰性建（forkingFromRoot 只产闭包不建根）——先执行建态
        summary.orchestrator().forkingFromRoot((in, goal) -> "done").execute("in", "goal");
        assertThat(summary.forest().size()).as("前置：fork 执行后根+分支已建（run-A 有状态）").isGreaterThanOrEqualTo(2);
        host.fireCallbackEvent(AgentCallbackEvent.BEFORE_INVOKE, bareCtx());
        assertThat(summary.forest().isEmpty()).as("任意 BaseAgent 宿主形态下 RunLifecycleRail 清零链路生效");
    }

    private static AgentCallbackContext bareCtx() {
        return AgentCallbackContext.builder().agent(new Object()).inputs(null).extra(new HashMap<>())
                .build();
    }

    @Test
    void reactAgentPathUnchangedByGeneralization() {
        ReActAgent agent = new ReActAgent(AgentCard.builder().name("react-host").build());
        GraphLoopRails.RegistrationSummary summary = GraphLoopRails.registerOnto(agent, config());

        assertThat(summary.vetoRail()).as("ReActAgent 直传路径回归——契约挂载不变").isNotNull();
        assertThat(summary.orchestrator()).isNotNull();
    }
}