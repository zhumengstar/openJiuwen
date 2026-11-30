/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import com.moaagent.agent.planning.StagePlan;
import com.moaagent.agent.planning.StagePlanningRail;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 阶段工具的进度统一由 ProgressNarrationCoordinator 输出；本轨道不再维护固定阶段文案。
 * 非阶段工具轮在关闭 narration 时仍可输出模型公开内容，开启 narration 时只输出最终回答。
 * stop 且无 tool_calls、且不属于未完成规划的中间回答时输出 final_answer_chunk。
 * onModelException 补未闭合 think_end（pair 原子发射下为防御路径，对齐 EdpaEventRail Rule 8）。
 *
 * @since 0.1.0
 */
public class ThinkingEventRail extends AgentRail {
    private final Map<String, Boolean> thinkOpen = new ConcurrentHashMap<>();
    private final boolean progressMode;

    public ThinkingEventRail() {
        this(false);
    }

    public ThinkingEventRail(boolean progressMode) {
        this.progressMode = progressMode;
    }

    @Override
    public int getPriority() {
        return 50;
    }

    @Override
    public void afterModelCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ModelCallInputs inputs)) {
            return;
        }
        if (!(inputs.getResponse() instanceof AssistantMessage msg)) {
            return;
        }
        if (hasStageToolCall(msg)) {
            return;
        }
        if (hasActivePlan(ctx)) {
            return;
        }
        if (progressMode) {
            if (isFinalAnswer(msg)) {
                EventEmitters.emit(ctx, FrontendEventType.FINAL_ANSWER_CHUNK,
                        Map.of("content", safe(msg.getContentAsString())));
            }
            return;
        }
        String sid = EventEmitters.sessionId(ctx);
        String reasoning = msg.getReasoningContent();
        String content = safe(msg.getContentAsString());
        // think 内容：reasoning 优先（推理模型）；占位级标点（长度<=1）视为无数据回退 content
        String thinkContent = (reasoning != null && reasoning.strip().length() > 1) ? reasoning : content;
        if (!thinkContent.isBlank()) {
            emitThinkPair(ctx, sid, thinkContent);
        }
        if (isFinalAnswer(msg)) {
            EventEmitters.emit(ctx, FrontendEventType.FINAL_ANSWER_CHUNK, Map.of("content", content));
        }
    }

    @Override
    public void onModelException(AgentCallbackContext ctx) {
        String sid = EventEmitters.sessionId(ctx);
        if (Boolean.TRUE.equals(thinkOpen.get(sid))) {
            EventEmitters.emit(ctx, FrontendEventType.THINK_END, Map.of());
            thinkOpen.put(sid, false);
        }
    }

    @Override
    public void afterInvoke(AgentCallbackContext ctx) {
        thinkOpen.remove(EventEmitters.sessionId(ctx));
    }

    private void emitThinkPair(AgentCallbackContext ctx, String sid, String thinkContent) {
        thinkOpen.put(sid, true);
        EventEmitters.emit(ctx, FrontendEventType.THINK_CHUNK, Map.of("content", thinkContent));
        EventEmitters.emit(ctx, FrontendEventType.THINK_END, Map.of());
        thinkOpen.put(sid, false);
    }

    private static boolean hasStageToolCall(AssistantMessage msg) {
        return msg.getToolCalls() != null && msg.getToolCalls().stream()
                .map(call -> call.getName()).anyMatch(name -> java.util.Set.of("stage_plan", "stage_bind_next",
                        "stage_finalize", "stage_execute_next", "stage_status").contains(name));
    }

    private static boolean hasActivePlan(AgentCallbackContext ctx) {
        try {
            StagePlan plan = StagePlanningRail.load(ctx.getSession());
            return plan.getPhase() != StagePlan.Phase.EMPTY && !plan.terminal();
        } catch (IllegalArgumentException | IllegalStateException exception) {
            return false;
        }
    }

    private static boolean isFinalAnswer(AssistantMessage msg) {
        boolean hasToolCalls = msg.getToolCalls() != null && !msg.getToolCalls().isEmpty();
        return "stop".equals(msg.getFinishReason()) && !hasToolCalls;
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }
}
