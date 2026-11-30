/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.testsupport;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.toolcontext.DaToolContext;
import com.openjiuwen.da.toolcontext.DaToolContextRail;

/**
 * 测试里构造 rail 回调上下文、取工具调用入参。
 *
 * @since 0.1.3
 */
public final class RailContexts {
    private RailContexts() {
    }

    /**
     * 一次工具调用的回调上下文，入参初值取自 ToolCall（同 core newToolCallContext）。
     *
     * @param call 模型发起的工具调用
     * @return 回调上下文
     */
    public static AgentCallbackContext toolCall(ToolCall call) {
        AgentCallbackContext ctx = toolCall(call.getName(), call.getArguments(), null);
        toolInputs(ctx).setToolCall(call);
        return ctx;
    }

    /**
     * 只带工具名、入参与结果的工具调用回调上下文。
     *
     * @param toolName 工具名
     * @param args 入参
     * @param result 工具结果
     * @return 回调上下文
     */
    public static AgentCallbackContext toolCall(String toolName, Object args, Object result) {
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolName(toolName);
        inputs.setToolArgs(args);
        inputs.setToolResult(result);
        return AgentCallbackContext.builder().inputs(inputs).build();
    }

    /**
     * 把 DA 工具上下文放进回调上下文的 extra（DaToolContextRail.beforeInvoke 解析出的那份）。
     *
     * @param ctx 回调上下文
     * @param context DA 工具上下文
     * @return 同一个回调上下文
     */
    public static AgentCallbackContext withContext(AgentCallbackContext ctx, DaToolContext context) {
        ctx.getExtra().put(DaToolContextRail.EXTRA_KEY, context);
        return ctx;
    }

    /**
     * 回调上下文里的工具调用入参。
     *
     * @param ctx 回调上下文
     * @return 工具调用入参
     */
    public static ToolCallInputs toolInputs(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs inputs) {
            return inputs;
        }
        throw new AssertionError("expected ToolCallInputs but was: " + ctx.getInputs());
    }
}
