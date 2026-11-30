/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.moaagent.agent.support;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.session.interaction.InteractiveInput;
import com.openjiuwen.core.singleagent.interrupt.InterruptConstants;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptionState;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.harness.rails.interrupt.InterruptRailSupport;

import java.util.Map;
import java.util.Optional;

/**
 * Builds MOA routing requests and restricts business receipts to their intended tool calls.
 *
 * @since 0.1.0
 */
public final class InterruptRequests {
    private InterruptRequests() { }

    /**
     * 读取原生恢复输入；存在显式调用映射时，禁止将其他调用或原始 metadata 当作回执。
     * MOA 将裸 Map 视为按调用 ID 索引的回执；结构化原始值应通过 InteractiveInput.rawInputs 传递。
     *
     * @param context 回调上下文
     * @param call 工具调用
     * @param railId 轨道标识
     * @return 当前调用的恢复值
     */
    public static Optional<Object> userInput(AgentCallbackContext context, ToolCall call, String railId) {
        Object raw = context.getExtra().get(InterruptConstants.RESUME_USER_INPUT_KEY);
        if (raw instanceof InteractiveInput input
                && input.getUserInputs() != null && !input.getUserInputs().isEmpty()
                && !input.getUserInputs().containsKey(call.getId())) {
            return Optional.empty();
        }
        if (raw instanceof Map<?, ?> map && !map.containsKey(call.getId())) {
            return Optional.empty();
        }
        if (!(raw instanceof Map<?, ?>)
                && !(raw instanceof InteractiveInput)
                && !railId.equals(ToolInterruptionState.railState(context)
                        .getPendingRailIds().get(call.getId()))) {
            return Optional.empty();
        }
        return InterruptRailSupport.userInput(context, call, railId);
    }

    /**
     * 创建带路由字段的中断请求。
     *
     * @param message 中断消息
     * @param routing 路由字段
     * @param schema 负载模式
     * @param autoConfirmKey 自动确认键
     * @return 中断请求
     */
    public static InterruptRequest create(String message, Map<String, Object> routing,
            Map<String, Object> schema, String autoConfirmKey) {
        InterruptRequest request = new InterruptRequest(message, schema, autoConfirmKey);
        request.getExtraFields().putAll(routing);
        return request;
    }

    /**
     * 创建带路由字段和中断标识的请求。
     *
     * @param message 中断消息
     * @param routing 路由字段
     * @param schema 负载模式
     * @param autoConfirmKey 自动确认键
     * @param id 中断标识
     * @return 中断请求
     */
    public static InterruptRequest create(String message, Map<String, Object> routing,
            Map<String, Object> schema, String autoConfirmKey, String id) {
        InterruptRequest request = create(message, routing, schema, autoConfirmKey);
        request.putExtraField("interrupt_id", id);
        return request;
    }
}
