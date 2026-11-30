/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.spike;

import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ModelCallInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 一次性探针用观测 Rail（Phase 3 spike #1/#2/#3 共用）。
 *
 * <p>beforeToolCall：把 ToolCallInputs 的工具名/入参/tool_call 键与类型打印（0.1.15 的
 * 载体是具体类 ToolCallInputs，不再是 0.1.14 的 values 平铺 map），然后按 {@link Mode}
 * 执行四种处置之一：放行 / 裸跳过 / 预置 tool_result+tool_msg 跳过 / 抛
 * IllegalStateException——用于对比「哪种处置真正拦截了工具调用、模型侧看到什么」。</p>
 *
 * <p>0.1.15 拦截机制（AbilityManager.lambda$railedExecuteStreamSingleToolCall$8 字节码实证）：
 * extra 里 {@code _skip_tool=true} 即跳过真实执行，预置的 ToolCallInputs.toolResult/toolMsg
 * 原样成为模型可见结果；0.1.14 的 ctx.reject(msg) 已删除。</p>
 *
 * <p>beforeModelCall：打印发往模型的 messages 列表（role+content 摘要），
 * 用于 spike #3 检查第二轮是否携带第一轮历史（conversation_id 长记忆是否接通），
 * 以及 spike #2 检查 system prompt 是否含技能段（风险 j）。</p>
 */
class DumpRail extends DeepAgentRail {
    private static final Logger log = LoggerFactory.getLogger(DumpRail.class);

    enum Mode {
        /**
         * 只观测不处置
         */
        PASS,
        /**
         * 仅 extra._skip_tool=true（0.1.15 无 ctx.reject；裸跳过 = 模型拿到空结果）
         */
        SKIP,
        /**
         * _skip_tool 前预置 toolResult / toolMsg（EditSafetyRail.rejectTool 同款三连）
         */
        SKIP_WITH_RESULT,
        /**
         * 抛 IllegalStateException（Python CustomerConsistencyRail 的 raise PermissionError 对应物）
         */
        THROW
    }

    private final String tag;
    private final Mode mode;
    private final String rejectMessage;

    /**
     * beforeToolCall 观测记录（键名/类型），测试断言用
     */
    final Map<String, String> observedValueTypes = new LinkedHashMap<>();
    volatile String observedToolName;
    volatile Object observedToolArgs;
    volatile int beforeToolCallCount;
    volatile int beforeModelCallCount;

    /**
     * 第一次 beforeModelCall 的 system 消息全文（spike #2 检查技能段注入，风险 j）
     */
    volatile String firstSystemContent;

    /**
     * 每次 beforeModelCall 的 messages 快照（role: content 摘要），spike #3 断言历史注入用
     */
    final List<String> messageSnapshots = new ArrayList<>();

    DumpRail(String tag, Mode mode, String rejectMessage) {
        this.tag = tag;
        this.mode = mode;
        this.rejectMessage = rejectMessage;
    }

    /**
     * beforeToolCall.
     *
     * @param ctx ctx
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        beforeToolCallCount++;
        EventInputs inputs = ctx.getInputs();
        log.info("[SPIKE][{}] beforeToolCall#{} inputs={}", tag, beforeToolCallCount,
                inputs == null ? "null" : inputs.getClass().getSimpleName());
        if (!(inputs instanceof ToolCallInputs toolInputs)) {
            return;
        }
        observedValueTypes.clear();
        record("tool_call", toolInputs.getToolCall());
        record("tool_name", toolInputs.getToolName());
        record("tool_args", toolInputs.getToolArgs());
        for (Map.Entry<String, String> e : observedValueTypes.entrySet()) {
            log.info("[SPIKE][{}]   key={} type={}", tag, e.getKey(), e.getValue());
        }
        observedToolName = toolInputs.getToolName();
        observedToolArgs = toolInputs.getToolArgs();

        switch (mode) {
            case PASS -> {
                // 放行
            }
            case SKIP -> skipTool(ctx);
            case SKIP_WITH_RESULT -> {
                // 预置工具结果再跳过：模型侧看到 rejectMessage 作为 tool 结果
                toolInputs.setToolResult(rejectMessage);

                // getToolCall() 已是 ToolCall 类型，instanceof 模式会被 javac 判为恒真而拒绝
                ToolCall call = toolInputs.getToolCall();
                if (call != null) {
                    toolInputs.setToolMsg(ToolMessage.builder()
                            .content(rejectMessage)
                            .toolCallId(call.getId())
                            .name(call.getName())
                            .build());
                }
                skipTool(ctx);
            }
            case THROW -> throw new IllegalStateException(rejectMessage);
        }
    }

    private static void skipTool(AgentCallbackContext ctx) {
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put("_skip_tool", true);
        }
    }

    private void record(String key, Object value) {
        observedValueTypes.put(key, value == null ? "null" : value.getClass().getName());
    }

    /**
     * beforeModelCall.
     *
     * @param ctx ctx
     */
    @Override
    public void beforeModelCall(AgentCallbackContext ctx) {
        beforeModelCallCount++;
        Object messages = null;
        Object tools = null;
        if (ctx.getInputs() instanceof ModelCallInputs modelInputs) {
            messages = modelInputs.getMessages();
            tools = modelInputs.getTools();
        }
        if (firstSystemContent == null && messages instanceof List<?> list) {
            for (Object o : list) {
                if (o instanceof BaseMessage msg && "system".equals(msg.getRole())) {
                    firstSystemContent = String.valueOf(msg.getContent());
                    break;
                }
            }
        }
        log.info("[SPIKE][{}] beforeModelCall#{} messages={}", tag, beforeModelCallCount,
                SpikeSupport.describeMessages(messages));
        messageSnapshots.add(SpikeSupport.describeMessages(messages));
        log.info("[SPIKE][{}]   tools={}", tag, SpikeSupport.truncate(
                SpikeSupport.toJson(tools), 600));
    }

    /**
     * afterToolCall.
     *
     * @param ctx ctx
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        Object toolResult = null;
        if (ctx.getInputs() instanceof ToolCallInputs toolInputs) {
            toolResult = toolInputs.getToolResult();
        }
        log.info("[SPIKE][{}] afterToolCall tool_result={}", tag, SpikeSupport.truncate(
                String.valueOf(toolResult), 400));
    }
}
