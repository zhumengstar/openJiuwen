/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.tools;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.tools.ToolOutput;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Optional;

/**
 * 工具结果 JSON 化 Rail——把 ToolOutput 信封序列化为 JSON 写回工具调用上下文，
 * 统一模型可见面（决策：2026-10-13 裁 1-B2）。
 *
 * <p>根因：core {@code AbilityManager} 以 {@code String.valueOf(toolResult)}
 * 构造模型消息，而 {@code ToolOutput.toString()} 是括号格式手写文本——模型看到
 * 的不是 JSON。本 Rail 在 AFTER_TOOL_CALL 窗口内把 ToolOutput 序列化为 JSON
 * 字符串，经 {@code ToolCallInputs.setToolResult/setToolMsg} 写回；core 的
 * {@code preferRewrittenInputs} 消费改写值，ToolTrackingRail（SSE 事件面）
 * 同样读到改写后的 JSON。</p>
 *
 * <p>优先级：110（高于 ToolTrackingRail 的 100）——改写先于 SSE 事件发射，
 * 模型消息与 SSE 事件拿到同一份 JSON。仅挂 DA 宿主 agent，不触其他消费方。</p>
 *
 * <p>序列化规则：ToolOutput 的 data 字段（Map/List/String/Number/Boolean）
 * 直接 Jackson 序列化；data 与 error 均空时序列化为 {@code {}}；error 非空时
 * 构造 {@code {"error": ...}} 简洁形态。非 ToolOutput 类型原样透传不改写。
 * 序列化失败返回空（保留原始 ToolOutput 不改写）。</p>
 *
 * @since 0.1.3
 */
public class DaToolResultJsonRail extends AgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(DaToolResultJsonRail.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /**
     * 构造 Rail（优先级 110——高于 ToolTrackingRail 的 100）。
     */
    public DaToolResultJsonRail() {
        setPriority(110);
    }

    /**
     * 工具调用后：ToolOutput 信封 → JSON 字符串写回（模型消息＋SSE 同源）。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterToolCall(final AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)) {
            return;
        }
        Object result = inputs.getToolResult();
        if (!(result instanceof ToolOutput output)) {
            // 非 ToolOutput（String 直返 / 自定义类型）——原样透传，不二次包装
            return;
        }
        String json = serialize(output).orElse(null);
        if (json != null) {
            inputs.setToolResult(json);
            String toolCallId = inputs.getToolCall() instanceof ToolCall call ? call.getId() : null;
            inputs.setToolMsg(new ToolMessage(json, toolCallId, inputs.getToolName()));
        }
    }

    private Optional<String> serialize(final ToolOutput output) {
        try {
            if (output.getError() != null && !output.getError().isBlank()) {
                return Optional.of(MAPPER.writeValueAsString(Map.of("error", output.getError())));
            }
            return Optional.of(MAPPER.writeValueAsString(output.getData() != null
                    ? output.getData() : Map.of()));
        } catch (JsonProcessingException ex) {
            // 序列化失败返回空——保留原始 ToolOutput 不改写（模型看到 toString 格式
            // 优于静默替换为空对象造成数据丢失）
            LOGGER.warn("tool result JSON serialization failed: {}", ex.getMessage());
            return Optional.empty();
        }
    }
}
