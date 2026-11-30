/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.EventInputs;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.DeepAgentRail;
import com.wealthpilot.common.json.JsonUtils;

import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 客户一致性硬拦截（防串户）。移植 Python backend/app/agent/runtime.py 的
 * {@code CustomerConsistencyRail.before_tool_call}（原逻辑：工具入参 customerId 与会话绑定
 * 客户不一致 → {@code raise PermissionError}）。
 *
 * <p><b>Java SDK 语义（0.1.15 字节码实证）</b>：
 * 0.1.14 的 {@code CallbackContext.reject()} + put/get KV 通道已删除。0.1.15 的否决范式为
 * <b>预置结果短路</b>（vendor 自己的 EditSafetyRail.rejectTool 同款）：beforeToolCall 里把
 * ToolCallInputs 的 toolResult/toolMsg 预置为拒绝文案并在 ctx extra 置 {@code _skip_tool}，
 * AbilityManager.executePreparedToolCall 看到预置结果即跳过真实工具执行、把拒绝文案作为
 * tool_result 回流给模型（避免模型认为调用失败反复重试至 max iterations）。</p>
 *
 * <p>入参键名（spike 锁定）：{@code tool_args} 为 JSON 字符串；解析对齐 Python
 * {@code _tool_args_dict}（dict 或 JSON 字符串双形态，失败→空 Map 静默放行）；
 * {@code customerId} 与 {@code customer_id} 两键都查。</p>
 *
 * @since 0.1.0
 */
public class CustomerConsistencyRail extends DeepAgentRail {
    private final int customerId;

    /**
     * 会话绑定客户的 BigInteger 形态（与 Python 无界 int(str(v)) 比较语义对齐，发现7）
     */
    private final BigInteger boundCustomerId;

    /**
     * CustomerConsistencyRail.
     *
     * @param customerId customerId
     */
    public CustomerConsistencyRail(int customerId) {
        this.customerId = customerId;
        this.boundCustomerId = BigInteger.valueOf(customerId);
    }

    /**
     * beforeToolCall.
     *
     * @param ctx ctx
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        EventInputs inputs = ctx.getInputs();
        if (!(inputs instanceof ToolCallInputs toolInputs)) {
            return;
        }
        Map<String, Object> args = toolArgsDict(toolInputs.getToolArgs());

        // 形态一：显式 customerId / customer_id 参数（Python for key in ("customerId","customer_id")）
        for (String key : new String[]{"customerId", "customer_id"}) {
            Object v = args.get(key);
            if (v == null) {
                continue;
            }

            // Python int(str(args[key])) 为无界整数：超 int 值（如 JSON 3000000000 → Long）
            // 也解析成功并参与不等比较（发现7）。BigInteger 与 Integer.parseInt 一样接受
            // Unicode Nd 数字（"٧"→7，实证），语义对齐；差异仅剩 Python 允许的下划线
            // 分隔（int("1_0")=10），JSON 数值/正常入参不出现，忽略。
            BigInteger requested;
            try {
                requested = new BigInteger(String.valueOf(v).trim());
            } catch (NumberFormatException e) {
                // 非十进制整数：对齐 Python try/except (TypeError, ValueError): pass —— 静默放行
                continue;
            }
            if (!requested.equals(boundCustomerId)) {
                veto(ctx, toolInputs,
                        "会话绑定客户 " + customerId + "，工具请求客户 " + v + "，已拦截（跨客户访问）");
                return;
            }
        }
    }

    /**
     * 0.1.15 否决三连（EditSafetyRail.rejectTool 同款，字节码实证）：预置 toolResult/toolMsg + _skip_tool。
     *
     * @param ctx ctx
     * @param toolInputs toolInputs
     * @param msg msg
     */
    private void veto(AgentCallbackContext ctx, ToolCallInputs toolInputs, String msg) {
        toolInputs.setToolResult(msg);
        ToolCall call = toolInputs.getToolCall();
        if (call != null) {
            toolInputs.setToolMsg(ToolMessage.builder()
                    .content(msg)
                    .toolCallId(call.getId())
                    .name(call.getName())
                    .build());
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null) {
            extra.put("_skip_tool", true);
        }
    }

    /**
     * Python _tool_args_dict：dict 直取 / JSON 字符串解析；非 dict、坏 JSON、null → 空 Map。
     *
     * @param raw raw
     * @return result
     */
    private static Map<String, Object> toolArgsDict(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        if (raw instanceof String s) {
            try {
                return JsonUtils.toMap(s);
            } catch (RuntimeException e) {
                return Map.of();
            }
        }
        return Map.of();
    }
}
