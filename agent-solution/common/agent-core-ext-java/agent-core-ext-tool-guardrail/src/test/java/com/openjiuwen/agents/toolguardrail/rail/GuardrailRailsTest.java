/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 白名单短路 Rail 与决策观察 Rail 的行为测试。
 *
 * @since 0.1.1
 */
@Tag("smoke")
class GuardrailRailsTest {
    private final List<GuardrailDecisionRecord> records = new ArrayList<>();

    @Test
    void gateRejectsToolOutsideAllowedList() {
        AgentCallbackContext ctx = contextFor("transfer_money", "call-1");
        gate(Map.of("allowed_tools", List.of("read_file"))).beforeToolCall(ctx);

        assertThat(ctx.getExtra()).containsEntry("_skip_tool", Boolean.TRUE);
        assertThat(inputs(ctx).getToolResult()).asString().startsWith("[PERMISSION_DENIED] ");
        assertThat((ToolMessage.class.cast(inputs(ctx).getToolMsg())).getToolCallId()).isEqualTo("call-1");
        assertThat(records).singleElement()
                .satisfies(record -> {
                    assertThat(record.getDecision()).isEqualTo(GuardrailDecision.SHORT_CIRCUIT_DENY);
                    assertThat(record.getToolName()).isEqualTo("transfer_money");
                    assertThat(record.getMatchedRule()).isEqualTo(AllowedToolsGateRail.MATCHED_RULE);
                });
    }

    @Test
    void gatePassesListedToolAndCollapsesShellAliases() {
        AgentCallbackContext listed = contextFor("read_file", "call-2");
        gate(Map.of("allowed_tools", List.of("read_file", "bash"))).beforeToolCall(listed);
        assertThat(listed.getExtra()).doesNotContainKey("_skip_tool");

        AgentCallbackContext aliased = contextFor("mcp_exec_command", "call-3");
        gate(Map.of("allowed_tools", List.of("bash"))).beforeToolCall(aliased);
        assertThat(aliased.getExtra()).doesNotContainKey("_skip_tool");
        assertThat(records).isEmpty();
    }

    @Test
    void gateTreatsMissingOrEmptyListAsUnconstrained() {
        AgentCallbackContext absent = contextFor("transfer_money", "call-4");
        gate(Map.of()).beforeToolCall(absent);
        assertThat(absent.getExtra()).doesNotContainKey("_skip_tool");

        AgentCallbackContext empty = contextFor("transfer_money", "call-5");
        gate(Map.of("allowed_tools", List.of())).beforeToolCall(empty);
        assertThat(empty.getExtra()).doesNotContainKey("_skip_tool");
    }

    @Test
    void gatePassesThroughWhenSnapshotSupplierFails() {
        AgentCallbackContext ctx = contextFor("transfer_money", "call-6");
        AllowedToolsGateRail rail = new AllowedToolsGateRail(() -> {
            throw new IllegalStateException("snapshot unavailable");
        }, records::add);

        assertThatCode(() -> rail.beforeToolCall(ctx)).doesNotThrowAnyException();
        assertThat(ctx.getExtra()).doesNotContainKey("_skip_tool");
    }

    @Test
    void theGateJudgesUniformlyWhetherOrNotThisIsAResume() {
        // agent-core 每次恢复都重放整条回调链。白名单判定是幂等的：首轮通过的工具，
        // 重放时同样通过，因此这里不做恢复态特判——特判买不到任何东西，只会掩盖链被重入的事实。
        AgentCallbackContext resumed = contextFor("read_file", "call-7");
        resumed.getExtra().put(com.openjiuwen.core.singleagent.interrupt.InterruptConstants.RESUME_USER_INPUT_KEY,
                "approved");

        gate(Map.of("allowed_tools", List.of("read_file"))).beforeToolCall(resumed);

        assertThat(resumed.getExtra()).doesNotContainKey("_skip_tool");
        assertThat(records).isEmpty();
    }

    @Test
    void observerRecordsEngineDenyWithParsedRule() {
        AgentCallbackContext ctx = contextFor("bash", "call-8");
        ctx.getExtra().put("_skip_tool", Boolean.TRUE);
        inputs(ctx).setToolResult("[PERMISSION_DENIED] rm_rf_root");

        new GuardrailDecisionObserverRail(records::add, null).beforeToolCall(ctx);

        assertThat(records).singleElement().satisfies(record -> {
            assertThat(record.getDecision()).isEqualTo(GuardrailDecision.DENY);
            assertThat(record.getMatchedRule()).isEqualTo("rm_rf_root");
            assertThat(record.getToolCallId()).isEqualTo("call-8");
        });
    }

    @Test
    void observerRecordsAllowAndUsesEnricherWhenSupplied() {
        AgentCallbackContext plain = contextFor("read_file", "call-9");
        new GuardrailDecisionObserverRail(records::add, null).beforeToolCall(plain);
        assertThat(records).singleElement().satisfies(record -> {
            assertThat(record.getDecision()).isEqualTo(GuardrailDecision.ALLOW);
            assertThat(record.getMatchedRule()).isEmpty();
        });

        records.clear();
        AgentCallbackContext enriched = contextFor("read_file", "call-10");
        new GuardrailDecisionObserverRail(records::add, (tool, args) -> "defaults.read").beforeToolCall(enriched);
        assertThat(records).singleElement()
                .satisfies(record -> assertThat(record.getMatchedRule()).isEqualTo("defaults.read"));
    }

    @Test
    void observerSkipsCallsAlreadyReportedByTheGate() {
        AgentCallbackContext ctx = contextFor("transfer_money", "call-11");
        gate(Map.of("allowed_tools", List.of("read_file"))).beforeToolCall(ctx);
        records.clear();

        new GuardrailDecisionObserverRail(records::add, null).beforeToolCall(ctx);

        assertThat(records).isEmpty();
    }

    @Test
    void listenerFailureNeverReachesTheToolCall() {
        AgentCallbackContext ctx = contextFor("transfer_money", "call-12");
        AllowedToolsGateRail rail = new AllowedToolsGateRail(() -> Map.of("allowed_tools", List.of("read_file")),
                record -> {
                    throw new IllegalStateException("audit sink down");
                });

        assertThatCode(() -> rail.beforeToolCall(ctx)).doesNotThrowAnyException();
        assertThat(ctx.getExtra()).containsEntry("_skip_tool", Boolean.TRUE);
    }

    @Test
    void railsCarryTheSharedChainPriorities() {
        assertThat(new AllowedToolsGateRail(Map::of, records::add).getPriority())
                .isEqualTo(ToolGuardrailPriorities.ALLOWED_TOOLS_GATE);
        assertThat(new GuardrailDecisionObserverRail(records::add, null).getPriority())
                .isEqualTo(ToolGuardrailPriorities.DECISION_OBSERVER);
        assertThat(ToolGuardrailPriorities.PERMISSION_INTERRUPT)
                .isGreaterThan(ToolGuardrailPriorities.DECISION_OBSERVER)
                .isLessThan(ToolGuardrailPriorities.ALLOWED_TOOLS_GATE);
        assertThat(ToolGuardrailPriorities.RESERVED_FLOOR).isLessThan(ToolGuardrailPriorities.DECISION_OBSERVER);
    }

    private AllowedToolsGateRail gate(Map<String, Object> snapshot) {
        return new AllowedToolsGateRail(() -> snapshot, records::add);
    }

    private ToolCallInputs inputs(AgentCallbackContext ctx) {
        if (ctx.getInputs() instanceof ToolCallInputs callInputs) {
            return callInputs;
        }
        throw new AssertionError("callback inputs are not a tool call: " + ctx.getInputs());
    }

    private AgentCallbackContext contextFor(String toolName, String toolCallId) {
        ToolCall toolCall = new ToolCall();
        toolCall.setId(toolCallId);
        toolCall.setName(toolName);
        ToolCallInputs callInputs = new ToolCallInputs();
        callInputs.setToolCall(toolCall);
        callInputs.setToolName(toolName);
        return AgentCallbackContext.builder().inputs(callInputs).extra(new HashMap<>()).build();
    }
}
