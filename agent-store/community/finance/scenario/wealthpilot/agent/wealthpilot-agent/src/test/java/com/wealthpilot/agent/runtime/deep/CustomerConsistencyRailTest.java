/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.wealthpilot.agent.runtime.deep;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

/**
 * CustomerConsistencyRail 单测（移植 Python backend/app/agent/runtime.py 的
 * CustomerConsistencyRail.before_tool_call + _tool_args_dict 行为，拦截语义为
 * 「reject + 回写 tool_result/tool_msg」三连）。
 *
 * <p>SDK 0.1.15 的载体换成 ToolCallInputs + AgentCallbackContext extra（0.1.14 的
 * CallbackContext put/get/reject 已删除）：否决 = 预置 toolResult/toolMsg + extra
 * {@code _skip_tool}=true（EditSafetyRail.rejectTool 同款，字节码实证）。
 * 断言一律读 ToolCallInputs 的 toolResult/toolMsg 与 ctx.getExtra()。</p>
 */
class CustomerConsistencyRailTest {
    private static final String EXPECTED_MSG = "会话绑定客户 1，工具请求客户 2，已拦截（跨客户访问）";

    private static final String TOOL_NAME =
            "mcp_wealth-assistant-customer_wealth_assistant_customer_detail";

    private final CustomerConsistencyRail rail = new CustomerConsistencyRail(1);

    /**
     * 组装 spike 实测形态的 ctx：inputs=ToolCallInputs（tool_args + 可选 tool_call 对象）。
     *
     * @param toolArgs toolArgs
     * @param withToolCall withToolCall
     * @return result
     */
    private AgentCallbackContext ctx(Object toolArgs, boolean withToolCall) {
        ToolCallInputs.ToolCallInputsBuilder builder = ToolCallInputs.builder()
                .toolName(TOOL_NAME);
        if (toolArgs != null) {
            builder.toolArgs(toolArgs);
        }
        if (withToolCall) {
            builder.toolCall(ToolCall.builder()
                    .id("call_42")
                    .name(TOOL_NAME)
                    .arguments("{}")
                    .build());
        }
        return AgentCallbackContext.builder()
                .inputs(builder.build())
                .extra(new LinkedHashMap<>())
                .build();
    }

    private ToolCallInputs inputs(AgentCallbackContext ctx) {
        return assertInstanceOf(ToolCallInputs.class, ctx.getInputs());
    }

    /**
     * 未拦截：toolResult/toolMsg 未预置、extra 无 _skip_tool
     *
     * @param ctx ctx
     */
    private void assertPassed(AgentCallbackContext ctx) {
        assertThat(inputs(ctx).getToolResult()).isNull();
        assertThat(inputs(ctx).getToolMsg()).isNull();
        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
    }

    /**
     * 已拦截：toolResult=toolMsg 内容=EXPECTED_MSG、extra._skip_tool=true
     *
     * @param ctx ctx
     */
    private void assertVetoed(AgentCallbackContext ctx) {
        assertThat(inputs(ctx).getToolResult()).isEqualTo(EXPECTED_MSG);
        ToolMessage msg = inputs(ctx).getToolMsg();
        assertThat(msg).isNotNull();
        assertThat(msg.getToolCallId()).isEqualTo("call_42");
        assertThat(msg.getName()).isEqualTo(TOOL_NAME);
        assertThat(msg.getContentAsString()).isEqualTo(EXPECTED_MSG);
        assertThat(ctx.getExtra().get("_skip_tool")).isEqualTo(true);
    }

    // ---------- 一致 → 放行 ----------

    @Test
    void mapArgs_matchingCustomerId_passes() {
        AgentCallbackContext ctx = ctx(Map.of("customerId", "1"), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void mapArgs_integerValueMatching_passes() {
        AgentCallbackContext ctx = ctx(Map.of("customerId", 1), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void underscoreKey_matching_passes() {
        AgentCallbackContext ctx = ctx(Map.of("customer_id", "1"), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    // ---------- 不一致 → 拦截（预置结果 + _skip_tool 三连） ----------

    @Test
    void mapArgs_mismatch_rejectsWithResultAndMsg() {
        AgentCallbackContext ctx = ctx(Map.of("customerId", "2"), true);
        rail.beforeToolCall(ctx);
        assertVetoed(ctx);
    }

    @Test
    void jsonStringArgs_mismatch_rejects() {
        // spike 实测：tool_args 是 JSON 字符串（ToolCall.getArguments() stringify）
        AgentCallbackContext ctx = ctx("{\"customerId\": \"2\", \"includeAssets\": true}", true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isEqualTo(EXPECTED_MSG);
        assertThat(ctx.getExtra().get("_skip_tool")).isEqualTo(true);
    }

    @Test
    void underscoreKey_mismatch_rejects() {
        AgentCallbackContext ctx = ctx(Map.of("customer_id", 2), true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isEqualTo(EXPECTED_MSG);
        assertThat(ctx.getExtra().get("_skip_tool")).isEqualTo(true);
    }

    @Test
    void secondKeyMismatch_rejectsEvenIfFirstMatches() {
        // Python 循环 ("customerId","customer_id") 两键都查：任一不一致即拦
        Map<String, Object> args = new HashMap<>();
        args.put("customerId", "1");
        args.put("customer_id", "2");
        AgentCallbackContext ctx = ctx(args, true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isEqualTo(EXPECTED_MSG);
    }

    @Test
    void mismatch_withoutToolCall_stillWritesResultButNoMsg() {
        // 无 tool_call 对象时：tool_result 照常预置，tool_msg 缺省（不 NPE）
        AgentCallbackContext ctx = ctx(Map.of("customerId", "2"), false);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isEqualTo(EXPECTED_MSG);
        assertThat(inputs(ctx).getToolMsg()).isNull();
    }

    // ---------- 容错 → 静默放行（对齐 Python try/except pass） ----------

    @Test
    void nonNumericValue_silentlyPasses() {
        AgentCallbackContext ctx = ctx(Map.of("customerId", "abc"), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void badJsonStringArgs_silentlyPasses() {
        AgentCallbackContext ctx = ctx("not-a-json{{{", true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void jsonArrayArgs_silentlyPasses() {
        // JSON 数组不是 dict → Python _tool_args_dict 返回 {} → 放行
        AgentCallbackContext ctx = ctx("[1,2,3]", true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void missingToolArgs_silentlyPasses() {
        AgentCallbackContext ctx = ctx(null, true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void nullValueForKey_silentlyPasses() {
        // Python: if key in args and args[key] is not None —— None 值跳过
        Map<String, Object> args = new HashMap<>();
        args.put("customerId", null);
        AgentCallbackContext ctx = ctx(args, true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void unrelatedArgs_silentlyPasses() {
        AgentCallbackContext ctx = ctx(Map.of("keyword", "养老", "page", 1), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    // ---------- 无界整数（回归·发现7：对齐 Python int(str(v)) 的无界语义） ----------
    @Test
    void superIntLongValue_rejected() {
        // JSON {"customerId": 3000000000} → Jackson Long；Python int() 解析成功 → 不等 → 拦截。
        // 旧实现 Integer.parseInt 抛 NumberFormatException 被静默放行（硬拦截弱于基线）
        AgentCallbackContext ctx = ctx(Map.of("customerId", 3000000000L), true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult())
                .isEqualTo("会话绑定客户 1，工具请求客户 3000000000，已拦截（跨客户访问）");
    }

    @Test
    void superIntJsonNumber_rejects() {
        AgentCallbackContext ctx = ctx("{\"customerId\": 3000000000}", true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isNotNull();
    }

    @Test
    void hugeNumericString_rejected() {
        AgentCallbackContext ctx = ctx(Map.of("customer_id", "99999999999999999999"), true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isNotNull();
    }

    @Test
    void unicodeDigitsMatchingBoundCustomer_passes() {
        // JDK17 实证：BigInteger("١")==1（与 Integer.parseInt 一样接受 Unicode Nd 数字），
        // 对齐 Python int("١")==1 → 相等放行
        AgentCallbackContext ctx = ctx(Map.of("customerId", "١"), true);
        rail.beforeToolCall(ctx);
        assertPassed(ctx);
    }

    @Test
    void unicodeDigitsMismatch_rejected() {
        // Python int("٢")==2 ≠ 1 → PermissionError；Java 同款拦截
        AgentCallbackContext ctx = ctx(Map.of("customerId", "٢"), true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isNotNull();
    }

    @Test
    void negativeValue_mismatch_rejected() {
        AgentCallbackContext ctx = ctx(Map.of("customerId", "-1"), true);
        rail.beforeToolCall(ctx);
        assertThat(inputs(ctx).getToolResult()).isNotNull();
    }
}
