/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.da.toolcontext;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.da.tools.DaJson;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 会话 / 租户保留键（{@code __da_session} / {@code __da_tenant}）只进本次执行。
 *
 * <p>保留键经工具入参把会话、租户带进池线程上的工具体。core 把 rail 改写的入参写回 ToolCall 对象
 * （AbilityManager.applyInputRewrites），而这个对象同时挂在对话历史的 assistant 消息上，于是保留键会进
 * 下一次模型请求（模型随后照抄）和权限确认的问句。本 rail：</p>
 * <ul>
 *     <li>beforeToolCall（优先级 1，排在权限确认 rail 90 之后，问句看不到保留键）：按真实会话、租户写入
 *     本次执行的入参，模型自己传的同名键一律被覆盖；</li>
 *     <li>afterToolCall / onToolException：把 ToolCall 上的入参恢复成注入前的样子，历史里不留保留键。</li>
 * </ul>
 * <p>模型自己带的保留键在 {@link DaToolContextRail} 里（权限确认之前）就去掉；每次模型调用前再把历史里残留的
 * 保留键清一遍（工具超时等没走到 afterToolCall 的路径、从检查点恢复的旧历史）。</p>
 *
 * @since 0.1.3
 */
public class DaReservedArgsRail extends AgentRail {
    /** 回调优先级：所有 beforeToolCall rail 里最后执行，在权限确认（90）之后。 */
    public static final int PRIORITY = 1;

    /** 保留键前缀。 */
    public static final String RESERVED_PREFIX = "__da_";

    private static final String ORIGINAL_ARGS_KEY = DaReservedArgsRail.class.getName() + ".originalArgs";

    /**
     * 构造。
     */
    public DaReservedArgsRail() {
        setPriority(PRIORITY);
    }

    /**
     * 执行前：按真实会话 / 租户写入保留键（只改本次执行的入参）。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs)
                || !(ctx.getExtra().get(DaToolContextRail.EXTRA_KEY) instanceof DaToolContext context)
                || Boolean.TRUE.equals(ctx.getExtra().get(DaToolContextRail.SKIP_TOOL_KEY))) {
            return;
        }
        Object args = inputs.getToolArgs();
        Optional<Map<String, Object>> parsedArgs = parseObject(args);
        if (parsedArgs.isEmpty()) {
            return;
        }
        Map<String, Object> parsed = parsedArgs.get();
        parsed.keySet().removeIf(DaReservedArgsRail::isReserved);
        parsed.put(DaToolContextRail.RESERVED_SESSION_KEY, context.sessionId());
        parsed.put(DaToolContextRail.RESERVED_TENANT_KEY, context.tenantId());
        ctx.getExtra().put(ORIGINAL_ARGS_KEY, args);
        inputs.setToolArgs(args instanceof String ? toJson(parsed) : parsed);
    }

    /**
     * 执行后：历史里的入参恢复成注入前的样子。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void afterToolCall(AgentCallbackContext ctx) {
        restore(ctx);
    }

    /**
     * 工具异常：同样恢复。
     *
     * @param ctx 回调上下文
     */
    @Override
    public void onToolException(AgentCallbackContext ctx) {
        restore(ctx);
    }

    private void restore(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs inputs) || !(inputs.getToolCall() instanceof ToolCall call)) {
            return;
        }
        Object original = ctx.getExtra().remove(ORIGINAL_ARGS_KEY);
        if (original != null) {
            call.setArguments(original instanceof String text ? text : toJson(original));
            inputs.setToolArgs(original);
            return;
        }
        stripReserved(call);
    }

    /**
     * 键是否为保留键。
     *
     * @param key 键
     * @return true 表示保留键
     */
    public static boolean isReserved(Object key) {
        return key != null && String.valueOf(key).startsWith(RESERVED_PREFIX);
    }

    /**
     * 去掉入参里的保留键（Map 或 JSON 对象文本）。
     *
     * @param args 入参
     * @return 去掉后的入参；没有保留键时原样返回同一个对象
     */
    public static Object withoutReserved(Object args) {
        if (args instanceof Map<?, ?> map) {
            if (map.keySet().stream().noneMatch(DaReservedArgsRail::isReserved)) {
                return args;
            }
            Map<String, Object> copy = stringKeys(map);
            copy.keySet().removeIf(DaReservedArgsRail::isReserved);
            return copy;
        }
        if (args instanceof String text && text.contains(RESERVED_PREFIX)) {
            Optional<Map<String, Object>> parsed = parseObject(text);
            if (parsed.isPresent() && parsed.get().keySet().removeIf(DaReservedArgsRail::isReserved)) {
                return toJson(parsed.get());
            }
        }
        return args;
    }

    /**
     * 清掉对话历史里 assistant 工具调用入参中的保留键（原地改 ToolCall）。
     *
     * @param messages 本次模型请求的消息
     * @return 清掉的工具调用数
     */
    public static int scrubHistory(List<?> messages) {
        if (messages == null) {
            return 0;
        }
        int scrubbed = 0;
        for (Object message : messages) {
            if (message instanceof AssistantMessage assistant && assistant.getToolCalls() != null) {
                for (ToolCall call : assistant.getToolCalls()) {
                    scrubbed += stripReserved(call) ? 1 : 0;
                }
            }
        }
        return scrubbed;
    }

    private static boolean stripReserved(ToolCall call) {
        if (call == null || call.getArguments() == null) {
            return false;
        }
        Object cleaned = withoutReserved(call.getArguments());
        if (cleaned == call.getArguments()) {
            return false;
        }
        call.setArguments(String.valueOf(cleaned));
        return true;
    }

    // 入参的可改副本：Map 直接复制，JSON 对象文本先解析；其余（含解析不了的文本）为空
    private static Optional<Map<String, Object>> parseObject(Object args) {
        if (args instanceof Map<?, ?> map) {
            return Optional.of(stringKeys(map));
        }
        return args instanceof String json && json.trim().startsWith("{")
                ? DaJson.parseMap(json).map(DaReservedArgsRail::stringKeys) : Optional.empty();
    }

    private static Map<String, Object> stringKeys(Map<?, ?> map) {
        Map<String, Object> copy = new LinkedHashMap<>();
        map.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    private static String toJson(Object value) {
        return DaJson.toJson(value).orElse(String.valueOf(value));
    }
}
