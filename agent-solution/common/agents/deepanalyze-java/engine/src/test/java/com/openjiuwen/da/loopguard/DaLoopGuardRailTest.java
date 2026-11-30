/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.loopguard;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.foundation.llm.schema.UserMessage;
import com.openjiuwen.core.foundation.tool.schema.ToolInfo;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * DaLoopGuardRail 单测：检测器信号（GuardState 直测）+ rail 级 steering 注入、
 * 过渡安全阀与 per-invocation 状态生命周期。
 *
 * @since 0.1.1
 */
class DaLoopGuardRailTest {
    private static final Set<String> SEARCH_TOOLS = Set.of("kb_search");
    private static final Set<String> PRODUCTION_TOOLS = Set.of("write_file");

    // ---------- GuardState 检测器直测 ----------

    @Test
    void saturation_thirdOverlappingSearch_firesHint() {
        // Given
        GuardState state = newState();
        Object results = Map.of("results", List.of(Map.of("id", "d1"), Map.of("id", "d2")));
        // When：三次检索结果键高度重叠
        state.onToolCall("kb_search", results);
        state.onToolCall("kb_search", results);
        Optional<String> hint = state.onToolCall("kb_search", results);
        // Then
        assertThat(hint).isPresent();
        assertThat(hint.get()).contains("高度重复");
    }

    @Test
    void saturation_resultsDiffer_noHint() {
        // Given
        GuardState state = newState();
        // When：三次检索结果键完全不同
        state.onToolCall("kb_search", Map.of("results", List.of(Map.of("id", "a1"))));
        state.onToolCall("kb_search", Map.of("results", List.of(Map.of("id", "b2"))));
        Optional<String> hint = state.onToolCall("kb_search", Map.of("results", List.of(Map.of("id", "c3"))));
        // Then
        assertThat(hint).isEmpty();
    }

    @Test
    void sameToolStreak_fourthConsecutive_firesHint() {
        // Given
        GuardState state = newState();
        state.onToolCall("bash", "r");
        state.onToolCall("bash", "r");
        state.onToolCall("bash", "r");
        // When：第四次连调
        Optional<String> hint = state.onToolCall("bash", "r");
        // Then
        assertThat(hint).isPresent();
        assertThat(hint.get()).contains("bash");
    }

    @Test
    void alternatingLoop_abab_firesHint() {
        // Given / When：A,B,A,B 交替
        GuardState state = newState();
        state.onToolCall("kb_search", Map.of("results", List.of(Map.of("id", "x"))));
        state.onToolCall("doc_read", "r");
        state.onToolCall("kb_search", Map.of("results", List.of(Map.of("id", "y"))));
        Optional<String> hint = state.onToolCall("doc_read", "r");
        // Then
        assertThat(hint).isPresent();
        assertThat(hint.get()).contains("交替循环");
    }

    @Test
    void dominance_singleToolOverSixtyPercent_firesHint() {
        // Given / When：21 轮全部调用 kb_search（结果去重防饱和干扰；streak 提示有冷却）
        GuardState state = newState();
        Optional<String> dominanceHint = Optional.empty();
        for (int index = 1; index <= 21; index++) {
            state.startTurn();
            Optional<String> hint = state.onToolCall("kb_search",
                    Map.of("results", List.of(Map.of("id", "doc-" + index))));
            if (hint.isPresent() && hint.get().contains("占所有工具调用")) {
                dominanceHint = hint;
            }
        }
        // Then：21/21 = 100% > 60% 且 count 21 > 15 且 total 21 > 20
        assertThat(dominanceHint).isPresent();
        assertThat(dominanceHint.get()).contains("kb_search").contains("100%");
    }

    @Test
    void exploration_eightTurnsWithoutProduction_firesAtSpacingTurn() {
        // Given / When：连续探索（read_file）无产出
        GuardState state = newState();
        Optional<String> hint = Optional.empty();
        for (int index = 0; index < 11 && hint.isEmpty(); index++) {
            hint = state.startTurn();
            state.onToolCall("read_file", "内容");
        }
        // Then：第 10 轮（5 的倍数）且探索轮次 ≥8 时提示
        assertThat(hint).isPresent();
        assertThat(hint.get()).contains("尚未生成任何输出内容");
    }

    @Test
    void exploration_productionToolResetsCounter_noHint() {
        // Given / When：探索中穿插产出工具
        GuardState state = newState();
        Optional<String> hint = Optional.empty();
        for (int index = 0; index < 12; index++) {
            Optional<String> turnHint = state.startTurn();
            if (turnHint.isPresent()) {
                hint = turnHint;
            }
            state.onToolCall(index % 2 == 0 ? "read_file" : "write_file", "内容");
        }
        // Then：产出重置探索计数，且写文件 alternating 之外不产探索提示
        assertThat(hint).isEmpty();
    }

    // ---------- rail 级行为 ----------

    @Test
    void afterToolCall_streakHint_pushedToSteeringQueue() {
        // Given
        DaLoopGuardRail rail = new DaLoopGuardRail();
        CapturingSteeringQueue queue = new CapturingSteeringQueue();
        AgentCallbackContext ctx = newCtx(null, queue, 10, 0);
        // When：同工具连调四次
        for (int index = 0; index < 4; index++) {
            rail.afterToolCall(ctx);
        }
        // Then：提示经 steering 通道待注入
        assertThat(queue.drained).anySatisfy(message -> assertThat(message).contains("bash"));
    }

    @Test
    void beforeModelCall_lastIteration_toolsSuppressedAndInlineHint() {
        // Given：最后一轮（remaining == 0），messages 可变、tools 在场
        DaLoopGuardRail rail = new DaLoopGuardRail();
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(new ArrayList<>());
        inputs.setTools(List.of(mock(ToolInfo.class)));
        AgentCallbackContext ctx = newCtx(inputs, new CapturingSteeringQueue(), 3, 2);
        // When
        rail.beforeModelCall(ctx);
        // Then：工具停用 + 安全阀指令直写本次 messages（不经 steering 队列）
        assertThat(inputs.getTools()).isNull();
        assertThat(inputs.getMessages()).hasSize(1);
        Object injected = inputs.getMessages().get(0);
        assertThat(injected).isInstanceOf(UserMessage.class);
        if (injected instanceof UserMessage userMessage) {
            assertThat(userMessage.getContentAsString()).contains("已到最后一轮");
        }
    }

    @Test
    void beforeModelCall_notLastIteration_toolsUntouched() {
        // Given：非最后一轮
        DaLoopGuardRail rail = new DaLoopGuardRail();
        ModelCallInputs inputs = new ModelCallInputs();
        inputs.setMessages(new ArrayList<>());
        List<ToolInfo> tools = List.of(mock(ToolInfo.class));
        inputs.setTools(new ArrayList<>(tools));
        List<Object> originalTools = inputs.getTools();
        AgentCallbackContext ctx = newCtx(inputs, new CapturingSteeringQueue(), 3, 0);
        // When
        rail.beforeModelCall(ctx);
        // Then
        assertThat(inputs.getTools()).isSameAs(originalTools);
        assertThat(inputs.getMessages()).isEmpty();
    }

    @Test
    void beforeModelCall_explorationHint_appendedToCurrentRequest() {
        // Given：连续多轮只探索不产出
        DaLoopGuardRail rail = new DaLoopGuardRail();
        CapturingSteeringQueue queue = new CapturingSteeringQueue();
        AgentCallbackContext ctx = newCtx(null, queue, 40, 0);
        rail.beforeInvoke(ctx);
        List<Object> requestMessages = new ArrayList<>();
        // When
        for (int turn = 0; turn < 12; turn++) {
            ModelCallInputs model = new ModelCallInputs();
            model.setMessages(new ArrayList<>());
            ctx.setInputs(model);
            rail.beforeModelCall(ctx);
            requestMessages.addAll(model.getMessages());
            ctx.setInputs(toolInputs());
            rail.afterToolCall(ctx);
        }
        // Then：探索提示直接附在当次请求上（经 steering 队列时，模型本轮直接作答也会被拖进下一轮）
        assertThat(requestMessages).anySatisfy(message -> assertThat(message).isInstanceOfSatisfying(
                UserMessage.class, user -> assertThat(user.getContentAsString())
                        .startsWith("[STEERING] ").contains("尚未生成任何输出内容")));
        assertThat(queue.drained).noneSatisfy(message -> assertThat(message).contains("尚未生成任何输出内容"));
    }

    @Test
    void invocationLifecycle_stateCreatedAndDisposed() {
        // Given
        DaLoopGuardRail rail = new DaLoopGuardRail();
        AgentCallbackContext first = newCtx(null, new CapturingSteeringQueue(), 5, 0);
        AgentCallbackContext second = newCtx(null, new CapturingSteeringQueue(), 5, 0);
        // When / Then：建档、独立、销毁
        rail.beforeInvoke(first);
        rail.beforeInvoke(second);
        assertThat(rail.trackedInvocationCount()).isEqualTo(2);
        rail.afterInvoke(first);
        assertThat(rail.trackedInvocationCount()).isEqualTo(1);
        assertThat(rail.stateForTest(first)).isEmpty();
        assertThat(rail.stateForTest(second)).isPresent();
        rail.afterInvoke(second);
        assertThat(rail.trackedInvocationCount()).isZero();
    }

    private static GuardState newState() {
        return new GuardState(SEARCH_TOOLS, PRODUCTION_TOOLS);
    }

    private static AgentCallbackContext newCtx(EventInputs inputs, Queue<String> queue, int maxIterations,
            int iteration) {
        AgentCallbackContext ctx = AgentCallbackContext.builder()
                .inputs(inputs == null ? toolInputs() : inputs)
                .build();
        ctx.initializeLoop(maxIterations);
        ctx.enterIteration(iteration);
        ctx.bindSteeringQueue(queue);
        return ctx;
    }

    private static ToolCallInputs toolInputs() {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName("bash");
        inputs.setToolResult("r");
        return inputs;
    }

    /**
     * steering 捕获桩（ReActAgent 每轮 drain 前暂存语义）。
     */
    private static final class CapturingSteeringQueue extends ConcurrentLinkedQueue<String> {
        private static final long serialVersionUID = 1L;

        private final List<String> drained = new ArrayList<>();

        @Override
        public boolean offer(String message) {
            drained.add(message);
            return super.offer(message);
        }

        /**
         * Reports captured steering messages awaiting inspection.
         *
         * @return whether a message is pending
         */
        public boolean hasPending() {
            return !drained.isEmpty();
        }
    }
}
