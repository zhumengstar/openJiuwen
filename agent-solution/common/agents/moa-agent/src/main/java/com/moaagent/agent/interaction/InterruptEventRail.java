/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.interaction;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.moaagent.agent.execution.local.LocalDelegationIds;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.openjiuwen.harness.rails.interrupt.AskUserRail.AskUserRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * interrupt_start（前端契约 §2）：onToolException 沿 cause 链识别 ToolInterruptException，
 * 过滤 a2a_delegate 委派等待中断（RemoteA2aInterruptRail 以 context._interrupt_kind 标记，
 * 非用户交互、前端无此事件，对齐 EdpaEventRail handleCallVersatileInterrupt 跳过）。
 * content 取 ask_user 工具参数 question（顶层或 questions[0].question）优先——生产路径
 * toolArgs 是 JSON 字符串（AbilityManager 直传 toolCall.getArguments()），须经 parseArgs
 * 解析；message 回退守卫（非空白且非 "ask_user" 字面量）为跨版本防御：0.1.13 及更早
 * AskUserRail 的 message 是 "ask_user" 字面量，0.1.15 起 message=formatMessageFromQuestions
 * 渲染文本。无跨轮状态（前端无 interrupt_end，spec §3.2）。
 *
 * @since 0.1.0
 */
public class InterruptEventRail extends DeepAgentRail {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Override
    public int priority() {
        return 50;
    }

    @Override
    public void onToolException(AgentCallbackContext ctx) {
        Throwable cause = ctx.getException();
        while (cause != null && !(cause instanceof ToolInterruptException)) {
            cause = cause.getCause();
        }
        if (!(cause instanceof ToolInterruptException tie)) {
            return;
        }
        if (isA2aDelegate(tie) || tie.getRequest() != null && Boolean.TRUE.equals(
                tie.getRequest().getExtraFields().get(LocalDelegationIds.LOCAL_CONTEXT))) {
            return;
        }
        String tool = ctx.getInputs() instanceof ToolCallInputs inputs && inputs.getToolName() != null
                ? inputs.getToolName() : "";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool", tool);
        payload.put("content", resolveContent(ctx, tie));
        if (tie.getRequest() instanceof AskUserRequest request) {
            payload.put("questions", request.getQuestions());
            copyPlanningContext(payload, request.getExtraFields());
        }
        Object interruptValue = tie.getRequest() == null ? null
                : tie.getRequest().getExtraFields().get("interrupt_id");
        String interruptId = interruptValue instanceof String value ? value : "";
        if (interruptId != null && !interruptId.isBlank()) {
            payload.put("interrupt_id", interruptId);
        }
        EventEmitters.emit(ctx, FrontendEventType.INTERRUPT_START, payload);
    }

    private static void copyPlanningContext(Map<String, Object> payload, Map<String, Object> context) {
        if (context == null) {
            return;
        }
        for (String key : List.of("stage_kind")) {
            if (context.containsKey(key)) {
                payload.put(key, context.get(key));
            }
        }
    }

    private static boolean isA2aDelegate(ToolInterruptException tie) {
        return tie.getRequest() != null && tie.getRequest().getExtraFields() != null
                && "a2a_delegate".equals(tie.getRequest().getExtraFields().get("_interrupt_kind"));
    }

    /**
     * content：ask_user question 优先 → 可用 message（非空白且非 "ask_user" 字面量）→ 空串。
     *
     * @param ctx 当前工具调用的轨道上下文
     * @param tie 包含交互请求的工具中断异常
     * @return 适合展示的交互问题；没有有效内容时为空字符串
     */
    private static String resolveContent(AgentCallbackContext ctx, ToolInterruptException tie) {
        String question = extractAskUserQuestion(ctx);
        if (!question.isBlank()) {
            return question;
        }
        String message = tie.getRequest() == null ? null : tie.getRequest().getMessage();
        if (message != null && !message.isBlank() && !"ask_user".equals(message)) {
            return message;
        }
        return "";
    }

    /**
     * 提取 ask_user 参数中的 question：顶层 question 或 questions[0].question（S1 脚本格式）。
     *
     * @param ctx 当前工具调用的轨道上下文
     * @return 工具参数中的交互问题；未提供时为空字符串
     */
    private static String extractAskUserQuestion(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return "";
        }
        Map<String, Object> args = parseArgs(inputs.getToolArgs());
        if (args.isEmpty()) {
            return "";
        }
        Object direct = args.get("question");
        if (direct != null && !String.valueOf(direct).isBlank()) {
            return String.valueOf(direct);
        }
        if (args.get("questions") instanceof List<?> questions && !questions.isEmpty()
                && questions.get(0) instanceof Map<?, ?> first) {
            Object nested = first.get("question");
            if (nested != null && !String.valueOf(nested).isBlank()) {
                return String.valueOf(nested);
            }
        }
        return "";
    }

    private static Map<String, Object> parseArgs(Object toolArgs) {
        if (toolArgs instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(String.valueOf(k), v));
            return result;
        }
        if (toolArgs instanceof String s && !s.isBlank()) {
            try {
                Map<String, Object> parsed = MAPPER.readValue(s, new TypeReference<Map<String, Object>>() {
                });
                return parsed == null ? Map.of() : parsed;
            } catch (JsonProcessingException e) {
                return Map.of();
            }
        }
        return Map.of();
    }
}
