/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.security.PermissionConfirmResponse;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.ToolPermissionHost;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 权限拦截 Rail 的行为测试：三态决策、确认中断成形与恢复分支的输入类型校验。
 *
 * @since 0.1.1
 */
class GuardrailPermissionRailTest {
    @Test
    void aCallAnEarlierRailAlreadyBlockedIsNotEvaluatedAtAll() {
        AgentCallbackContext ctx = contextFor("bash", "call-1");
        ctx.getExtra().put("_skip_tool", Boolean.TRUE);
        Object resultBefore = inputsOf(ctx).getToolResult();

        rail(Map.of("*", "deny")).beforeToolCall(ctx);

        // 引擎完全没有介入：结果未被改写，也没有产生确认中断
        assertThat(inputsOf(ctx).getToolResult()).isEqualTo(resultBefore);
    }

    @Test
    void anAllowedCallPassesThroughUntouched() {
        AgentCallbackContext ctx = contextFor("read_file", "call-2");

        rail(Map.of("*", "allow")).beforeToolCall(ctx);

        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
        assertThat(inputsOf(ctx).getToolResult()).isNull();
    }

    @Test
    void aDeniedCallIsSkippedWithCoreDenialSemantics() {
        AgentCallbackContext ctx = contextFor("bash", "call-3");

        rail(Map.of("*", "deny")).beforeToolCall(ctx);

        assertThat(ctx.getExtra()).containsEntry("_skip_tool", Boolean.TRUE);
        assertThat(inputsOf(ctx).getToolResult()).asString().startsWith("[PERMISSION_DENIED] ");
    }

    @Test
    void anAskDecisionRaisesAnInterruptCarryingTheConfirmationContent() {
        AgentCallbackContext ctx = contextFor("bash", "call-4");

        Throwable thrown = org.assertj.core.api.Assertions
                .catchThrowable(() -> rail(Map.of("*", "ask")).beforeToolCall(ctx));

        var request = requestOf(thrown);
        assertThat(payloadOf(request)).containsEntry("actions", List.of("allow", "reject", "cancel"))
                .containsKeys("command_summary", "risk_hint");
        // 工具调用标识不进载荷，客户端用中断请求的一等字段
        assertThat(request.getMessage()).isNotBlank();
    }

    @Test
    void aResumedCallAppliesTheUsersAnswerInsteadOfAskingAgain() {
        AgentCallbackContext allowed = contextFor("bash", "call-5");
        allowed.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                Map.of("call-5", new PermissionConfirmResponse(true, "", false, false)));

        rail(Map.of("*", "ask")).beforeToolCall(allowed);

        assertThat(allowed.getExtra()).doesNotContainKey("_skip_tool");

        AgentCallbackContext refused = contextFor("bash", "call-6");
        refused.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                Map.of("call-6", new PermissionConfirmResponse(false, "no", false, false)));

        rail(Map.of("*", "ask")).beforeToolCall(refused);

        assertThat(refused.getExtra()).containsEntry("_skip_tool", Boolean.TRUE);
    }

    @Test
    void aContextWithoutToolCallInputsIsIgnored() {
        AgentCallbackContext ctx = AgentCallbackContext.builder().extra(new HashMap<>()).build();

        rail(Map.of("*", "deny")).beforeToolCall(ctx);

        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
    }

    @Test
    void theConfirmationQuotesTheRulesTheEngineActuallyMatched() {
        // 业务 Rail 可能改写回调入参，护栏必须以引擎实际看到的那份取回命中规则，
        // 否则弹窗引用的规则会来自另一次调用。
        AgentCallbackContext ctx = contextFor("bash", "call-8");
        inputsOf(ctx).setToolArgs(Map.of("command", "rm -rf /"));

        Throwable thrown = org.assertj.core.api.Assertions
                .catchThrowable(() -> rail(Map.of("*", "ask")).beforeToolCall(ctx));

        Map<String, Object> payload = payloadOf(requestOf(thrown));
        assertThat(payload).containsEntry("command_summary", "rm -rf /");
        assertThat(payload.get("matched_rules")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.LIST).isNotEmpty();
    }

    @Test
    void theInterruptCarriesADispatchMarkerTheRuntimePassesThrough() {
        AgentCallbackContext ctx = contextFor("bash", "call-9");

        Throwable thrown = org.assertj.core.api.Assertions
                .catchThrowable(() -> rail(Map.of("*", "ask")).beforeToolCall(ctx));

        var request = requestOf(thrown);
        assertThat(request.getExtraFields()).containsEntry("_interrupt_kind", "tool_permission_ask")
                // core 写入的上下文键必须原样保留
                .containsEntry("tool_name", "bash");
        assertThat(payloadOf(request)).containsKeys("actions", "matched_rules");
    }

    @Test
    void aResumeInputFromAnotherInterruptKindIsNotReadAsAConfirmation() {
        // 委托远端结果以同一 tool_call_id 投递时，core 的解析会把它读成"缺少批准字段"→拒绝。
        // 类型校验把它归零，调用回到重新评估而不是被误判。
        AgentCallbackContext ctx = contextFor("bash", "call-10");
        ctx.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                Map.of("call-10", Map.of("remoteResult", "done")));

        Throwable thrown = org.assertj.core.api.Assertions
                .catchThrowable(() -> rail(Map.of("*", "ask")).beforeToolCall(ctx));

        assertThat(thrown).isInstanceOf(ToolInterruptException.class);
        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
    }

    @Test
    void aPlainTextResumeInputIsAlsoIgnored() {
        AgentCallbackContext ctx = contextFor("bash", "call-11");
        ctx.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                Map.of("call-11", "确认"));

        Throwable thrown = org.assertj.core.api.Assertions
                .catchThrowable(() -> rail(Map.of("*", "ask")).beforeToolCall(ctx));

        assertThat(thrown).isInstanceOf(ToolInterruptException.class);
        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
    }

    @Test
    void theRailDeclaresTheChainPriority() {
        assertThat(rail(Map.of("*", "allow")).getPriority())
                .isEqualTo(ToolGuardrailPriorities.PERMISSION_INTERRUPT);
    }

    @Test
    void withoutAMapperCoreSOwnInterruptIsHandedBackUnchanged() {
        AgentCallbackContext ctx = contextFor("bash", "call-7");
        Map<String, Object> snapshot = snapshot(Map.of("*", "ask"));
        PermissionEngine engine = new PermissionEngine(snapshot, null, null, null);
        ToolPermissionHost host = new ToolPermissionHost();
        host.setPermissionsSnapshotSupplier(() -> snapshot);
        GuardrailPermissionRail bare = new GuardrailPermissionRail(engine, host, null);

        assertThatThrownBy(() -> bare.beforeToolCall(ctx)).isInstanceOf(ToolInterruptException.class)
                .satisfies(thrown -> assertThat(requestOf(thrown).getExtraFields())
                        .doesNotContainKey(PermissionAskInterruptMapper.GUARDRAIL_ASK_KEY));
    }

    private static GuardrailPermissionRail rail(Map<String, String> defaults) {
        Map<String, Object> snapshot = snapshot(defaults);
        PermissionEngine engine = new PermissionEngine(snapshot, null, null, null);
        ToolPermissionHost host = new ToolPermissionHost();
        host.setPermissionsSnapshotSupplier(() -> snapshot);
        return new GuardrailPermissionRail(engine, host,
                new PermissionAskInterruptMapper(engine, null, RiskHintResolver.defaults()));
    }

    private static Map<String, Object> snapshot(Map<String, String> defaults) {
        return Map.of("enabled", true, "schema", "tiered_policy", "permission_mode", "normal", "defaults", defaults);
    }

    private static InterruptRequest requestOf(Throwable thrown) {
        if (thrown instanceof ToolInterruptException interrupt) {
            return interrupt.getRequest();
        }
        throw new AssertionError("not a tool interrupt: " + thrown);
    }

    private static ToolCallInputs inputsOf(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs callInputs) {
            return callInputs;
        }
        throw new AssertionError("callback inputs are not a tool call: " + ctx.getInputs());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(InterruptRequest req) {
        return (Map<String, Object>) req.getExtraFields().get(PermissionAskInterruptMapper.GUARDRAIL_ASK_KEY);
    }

    private static AgentCallbackContext contextFor(String toolName, String toolCallId) {
        ToolCall toolCall = new ToolCall();
        toolCall.setId(toolCallId);
        toolCall.setName(toolName);
        toolCall.setArguments("{\"command\":\"ls -la\"}");
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(toolCall);
        inputs.setToolName(toolName);
        inputs.setToolArgs(Map.of("command", "ls -la"));
        return AgentCallbackContext.builder().inputs(inputs)
                .extra(new HashMap<>()).build();
    }
}
