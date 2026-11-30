/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import com.openjiuwen.core.singleagent.schema.AgentCard;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 循环收敛行为验证（评测失败模式复现）：脚本化模型每轮都调用 kb_search 永不自发收敛——
 * 无护栏时 15/3 轮硬截断报 Max iterations；挂 DaLoopGuardRail 后过渡安全阀在最后一轮
 * 停用工具并直写作答指令，任务以正常终答收尾而非错误。
 *
 * @since 0.1.1
 */
class DaLoopGuardConvergenceTest {
    private static final String KB_TOOL = "kb_search";
    private static final String ANSWER = "基于已检索内容的最终答案";

    @BeforeEach
    void setUpInfra() {
        CheckpointerFactory.setDefaultCheckpointer(new InMemoryCheckpointer());
        Runner.setConfig(RunnerConfig.DEFAULT);
    }

    @AfterEach
    void removeKbTool() {
        Runner.resourceMgr().removeTool(KB_TOOL, null, TagMatchStrategy.ALL, true);
    }

    @Test
    void guardMounted_alwaysToolCall_valveForcesAnswer() throws Exception {
        // Given：真实 kb_search 工具 + 永调用工具的脚本化模型（工具被停用时作答）
        LocalFunction kbTool = newKbTool();
        Runner.resourceMgr().addTool(kbTool, null);
        AtomicInteger invokeCount = new AtomicInteger();
        AtomicBoolean lastCallToolsSuppressed = new AtomicBoolean(false);
        AtomicBoolean valveInstructionSeen = new AtomicBoolean(false);
        ReActAgent agent = newAgent(invokeCount, lastCallToolsSuppressed, valveInstructionSeen, 3);
        agent.getAbilityManager().add(kbTool.getCard());
        agent.registerRail(new DaLoopGuardRail());
        // When
        Map<?, ?> result = invoke(agent);
        // Then：模型恰好被调 3 次（预算不变），最后一次工具被停用且收到安全阀指令
        assertThat(invokeCount.get()).isEqualTo(3);
        assertThat(lastCallToolsSuppressed).isTrue();
        assertThat(valveInstructionSeen).isTrue();
        // Then：任务以正常终答收尾，不是 Max iterations 错误
        assertThat(result.get("output")).isEqualTo(ANSWER);
        assertThat(result.get("result_type")).isEqualTo("answer");
    }

    @Test
    void guardAbsent_alwaysToolCall_maxIterationsError() throws Exception {
        // Given：同款脚本化模型但不挂护栏（对照组）
        LocalFunction kbTool = newKbTool();
        Runner.resourceMgr().addTool(kbTool, null);
        AtomicInteger invokeCount = new AtomicInteger();
        ReActAgent agent = newAgent(invokeCount, new AtomicBoolean(), new AtomicBoolean(), 3);
        agent.getAbilityManager().add(kbTool.getCard());
        // When
        Map<?, ?> result = invoke(agent);
        // Then：硬截断错误（评测失败模式原样复现）
        assertThat(invokeCount.get()).isEqualTo(3);
        assertThat(String.valueOf(result.get("output"))).contains("Max iterations reached");
    }

    private static ReActAgent newAgent(AtomicInteger invokeCount, AtomicBoolean toolsSuppressed,
            AtomicBoolean valveSeen, int maxIterations) throws Exception {
        ReActAgent agent = new ReActAgent(AgentCard.builder().id("loop-guard-conv").name("loop-guard-conv")
                .description("loop guard convergence probe").build());
        agent.configure(ReActAgentConfig.builder().maxIterations(maxIterations)
                .promptTemplate(List.of(Map.of("role", "system", "content", "loop guard probe")))
                .build());
        Model model = mock(Model.class);
        when(model.invoke(org.mockito.ArgumentMatchers.anyList(), any(ModelInvokeOptions.class)))
                .thenAnswer(invocation -> {
                    int call = invokeCount.incrementAndGet();
                    Object tools = (ModelInvokeOptions.class.cast(invocation.getArgument(1))).getTools();
                    if (tools == null || tools instanceof List<?> toolList && toolList.isEmpty()) {
                        // 安全阀已停用工具：核对指令在场后作答
                        toolsSuppressed.set(true);
                        if (hasValveInstruction(invocation.getArgument(0))) {
                            valveSeen.set(true);
                        }
                        return CompletableFuture.completedFuture(new AssistantMessage(ANSWER));
                    }
                    return CompletableFuture.completedFuture(AssistantMessage.builder().content("")
                            .toolCalls(List.of(ToolCall.builder().id("tc-" + call).name(KB_TOOL)
                                    .arguments("{\"q\":\"x\"}").index(0).build()))
                            .finishReason("tool_calls").build());
                });
        agent.setLlm(model);
        return agent;
    }

    private static boolean hasValveInstruction(Object messages) {
        if (!(messages instanceof List<?> list)) {
            return false;
        }
        for (Object item : list) {
            if (item instanceof BaseMessage message
                    && message.getContentAsString().contains("已到最后一轮")) {
                return true;
            }
        }
        return false;
    }

    private static LocalFunction newKbTool() {
        ToolCard card = ToolCard.builder().id(KB_TOOL).name(KB_TOOL)
                .description("loop guard probe kb tool")
                .inputParams(Map.of("type", "object",
                        "properties", Map.of("q", Map.of("type", "string")), "required", List.of()))
                .build();
        return new LocalFunction(card, (LocalFunction.ContextFunction) (inputs, kwargs) ->
                Map.of("results", List.of(Map.of("id", "doc-1", "title", "命中片段"))));
    }

    private static Map<?, ?> invoke(ReActAgent agent) {
        Object result = agent.invoke(Map.of("query", "检索任务", "conversation_id", "loop-guard-conv"), null);
        assertThat(result).isInstanceOf(Map.class);
        if (result instanceof Map<?, ?> map) {
            return map;
        }
        throw new IllegalStateException("invoke result is not a Map");
    }
}
