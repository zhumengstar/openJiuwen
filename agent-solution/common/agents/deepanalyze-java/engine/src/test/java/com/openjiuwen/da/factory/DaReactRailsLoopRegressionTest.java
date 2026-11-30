/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.factory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.openjiuwen.agents.reactrails.observability.ReactRailsObservability;
import com.openjiuwen.core.foundation.llm.Model;
import com.openjiuwen.core.foundation.llm.ModelInvokeOptions;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.tool.ToolCard;
import com.openjiuwen.core.foundation.tool.function.LocalFunction;
import com.openjiuwen.core.runner.Runner;
import com.openjiuwen.core.runner.RunnerConfig;
import com.openjiuwen.core.runner.base.TagMatchStrategy;
import com.openjiuwen.core.session.checkpointer.CheckpointerFactory;
import com.openjiuwen.core.session.checkpointer.InMemoryCheckpointer;
import com.openjiuwen.core.singleagent.agents.ReActAgent;
import com.openjiuwen.core.singleagent.agents.ReActAgentConfig;
import com.openjiuwen.core.singleagent.rail.AgentCallbackEvent;
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 认知 rails 装配后循环语义回归测试（GAP-054-08 承接类）：ReactRailsObservability 装配后
 * ReAct 循环语义不变——挂载断言（ObservingRail 三事件挂钩在场）+ 脚本化模型驱动真实循环
 * （直接应答终止 / 工具迭代后应答 / 轮次预算封顶）。
 *
 * @since 0.1.1
 */
class DaReactRailsLoopRegressionTest {
    private static final String ECHO_TOOL = "rails_echo_tool";
    private static final String ANSWER = "rails-loop-final";

    @BeforeEach
    void setUpInfra() {
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        Runner.setConfig(RunnerConfig.DEFAULT);
    }

    @AfterEach
    void removeEchoTool() {
        Runner.resourceMgr().removeTool(ECHO_TOOL, null, TagMatchStrategy.ALL, true);
    }

    @Test
    void install_registersObservingRailFanOutHooks() {
        // Given：未装配 rails 的 ReActAgent，三事件均无挂钩
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("rails-mount").name("rails-mount").build());
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.AFTER_MODEL_CALL)).isFalse();
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.AFTER_TOOL_CALL)).isFalse();
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.ON_TOOL_EXCEPTION)).isFalse();
        // When：DaAgentFactory 同款装配
        ReactRailsObservability.install(agent);
        // Then：ObservingRail 三事件挂钩全部在场
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.AFTER_MODEL_CALL)).isTrue();
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.AFTER_TOOL_CALL)).isTrue();
        assertThat(agent.getAgentCallbackManager().hasHooks(AgentCallbackEvent.ON_TOOL_EXCEPTION)).isTrue();
    }

    @Test
    void railsMounted_directAnswer_loopTerminates() throws Exception {
        // Given：脚本化模型首轮即终答，rails 已装配
        AtomicInteger invokeCount = new AtomicInteger();
        ReActAgent agent = newAgent(Mode.DIRECT_ANSWER, invokeCount, 5);
        ReactRailsObservability.install(agent);
        // When
        Map<?, ?> result = invoke(agent, "rails-loop-direct");
        // Then：单轮终止，输出即终答
        assertThat(invokeCount.get()).isEqualTo(1);
        assertThat(result.get("output")).isEqualTo(ANSWER);
    }

    @Test
    void railsMounted_toolIterationThenAnswer_loopSemanticsIntact() throws Exception {
        // Given：脚本化模型首轮发起工具调用、次轮据工具结果终答
        AtomicBoolean toolExecuted = new AtomicBoolean(false);
        LocalFunction echoTool = newEchoTool(toolExecuted);
        Runner.resourceMgr().addTool(echoTool, null);
        AtomicInteger invokeCount = new AtomicInteger();
        ReActAgent agent = newAgent(Mode.ONE_TOOL_THEN_ANSWER, invokeCount, 5);
        agent.getAbilityManager().add(echoTool.getCard());
        ReactRailsObservability.install(agent);
        // When
        Map<?, ?> result = invoke(agent, "rails-loop-tool");
        // Then：两轮迭代（工具真实执行），终答携带工具结果
        assertThat(invokeCount.get()).isEqualTo(2);
        assertThat(toolExecuted).isTrue();
        assertThat(String.valueOf(result.get("output"))).contains(ANSWER).contains("echo-pong");
    }

    @Test
    void railsMounted_alwaysToolCall_maxIterationsBudgetRespected() throws Exception {
        // Given：脚本化模型永远发起工具调用，轮次预算 2
        AtomicBoolean toolExecuted = new AtomicBoolean(false);
        LocalFunction echoTool = newEchoTool(toolExecuted);
        Runner.resourceMgr().addTool(echoTool, null);
        AtomicInteger invokeCount = new AtomicInteger();
        ReActAgent agent = newAgent(Mode.ALWAYS_TOOL, invokeCount, 2);
        agent.getAbilityManager().add(echoTool.getCard());
        ReactRailsObservability.install(agent);
        // When
        invoke(agent, "rails-loop-budget");
        // Then：循环在预算处封顶（模型恰好被调 2 次），无失控迭代
        assertThat(invokeCount.get()).isEqualTo(2);
    }

    private static ReActAgent newAgent(Mode mode, AtomicInteger invokeCount, int maxIterations)
            throws Exception {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("rails-loop-" + maxIterations)
                .name("rails-loop-" + maxIterations).description("rails loop regression agent").build());
        agent.configure(ReActAgentConfig.builder().maxIterations(maxIterations)
                .promptTemplate(List.of(Map.of("role", "system", "content", "deterministic rails probe")))
                .build());
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.anyList(), any(ModelInvokeOptions.class)))
                .thenAnswer(invocation -> CompletableFuture
                        .completedFuture(scriptedAnswer(mode, invokeCount, invocation.getArgument(0))));
        agent.setLlm(model);
        return agent;
    }

    private static AssistantMessage scriptedAnswer(Mode mode, AtomicInteger invokeCount, Object messages) {
        int call = invokeCount.incrementAndGet();
        Optional<String> toolContent = lastToolContent(messages);
        if (mode == Mode.DIRECT_ANSWER) {
            return new AssistantMessage(ANSWER);
        }
        if (mode == Mode.ONE_TOOL_THEN_ANSWER && toolContent.isPresent()) {
            return new AssistantMessage(ANSWER + ":" + toolContent.get());
        }
        if (mode == Mode.ONE_TOOL_THEN_ANSWER && call > 1) {
            return new AssistantMessage(ANSWER + ":no-tool-message");
        }
        return AssistantMessage.builder().content("")
                .toolCalls(List.of(ToolCall.builder().id("tc-" + call).name(ECHO_TOOL)
                        .arguments("{}").index(0).build()))
                .finishReason("tool_calls").build();
    }

    private static Optional<String> lastToolContent(Object messages) {
        String content = null;
        if (messages instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof BaseMessage message && "tool".equals(message.getRole())) {
                    content = message.getContentAsString();
                }
            }
        }
        return Optional.ofNullable(content);
    }

    private static LocalFunction newEchoTool(AtomicBoolean executed) {
        ToolCard card = ToolCard.builder().id(ECHO_TOOL).name(ECHO_TOOL)
                .description("rails regression echo tool")
                .inputParams(Map.of("type", "object", "properties", Map.of(), "required", List.of()))
                .build();
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) -> {
            executed.set(true);
            return "echo-pong";
        });
    }

    private static Map<?, ?> invoke(ReActAgent agent, String query) {
        Object result = agent.invoke(Map.of("query", query, "conversation_id", "rails-regression"), null);
        assertThat(result).isInstanceOf(Map.class);
        if (result instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalStateException("invoke result is not a Map");
    }

    /**
     * 脚本化模型应答模式。
     */
    private enum Mode {
        DIRECT_ANSWER,
        ONE_TOOL_THEN_ANSWER,
        ALWAYS_TOOL
    }
}
