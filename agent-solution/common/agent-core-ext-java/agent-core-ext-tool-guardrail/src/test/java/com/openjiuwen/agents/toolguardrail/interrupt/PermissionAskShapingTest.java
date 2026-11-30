/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator;
import com.openjiuwen.agents.toolguardrail.config.FileGuardConfig;
import com.openjiuwen.agents.toolguardrail.config.ToolGuardrailConfig;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.harness.security.PermissionConfirmResponse;
import com.openjiuwen.harness.security.PermissionEngine;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 确认中断成形与确认受理的测试：载荷落位、话术、命中规则与动作集合。
 *
 * @since 0.1.1
 */
class PermissionAskShapingTest {
    private static final Map<String, Object> ARGS = Map.of("command", "rm -rf /tmp/x");

    private final List<GuardrailDecisionRecord> records = new ArrayList<>();

    @Test
    void theContentGoesIntoContextAndLeavesEverythingElseAlone() {
        InterruptRequest original = coreRequest();
        original.getExtraFields().put("core_future_field", "keep me");

        InterruptRequest enriched = mapper(null).enrich(original, toolCall("bash", "call-1"), ARGS);

        assertThat(payloadOf(enriched)).containsEntry("command_summary", "rm -rf /tmp/x")
                .containsEntry("actions", List.of("allow", "reject", "cancel"))
                .containsKeys("matched_rules", "file_guard_hits", "risk_hint");
        assertThat(enriched.getExtraFields())
                .containsEntry(PermissionAskInterruptMapper.INTERRUPT_KIND_KEY, "tool_permission_ask");
        // 只补两个 context 键并改写 message：core 写入的上下文与其它字段一律保留
        assertThat(enriched.getExtraFields()).containsEntry("tool_name", "bash")
                .containsEntry("core_future_field", "keep me");
        assertThat(enriched.getExtraFields().get("interrupt_id"))
                .isEqualTo(original.getExtraFields().get("interrupt_id"));
        assertThat(enriched.getPayloadSchema()).isEqualTo(original.getPayloadSchema());
    }

    @Test
    void messageNamesTheToolAndLeavesTheWordingToTheClient() {
        InterruptRequest enriched = mapper(null).enrich(coreRequest(), toolCall("bash", "call-1b"), ARGS);

        // 话术归前端：message 只是通用客户端的兜底，不含分级、不含内部规则标识
        assertThat(enriched.getMessage()).isNotBlank().contains("bash")
                .doesNotContain("{").doesNotContain("tiered_policy").doesNotContain("high");
        // 三项刻意不进载荷：种类在 context、兜底描述在 message、工具标识是一等字段
        assertThat(payloadOf(enriched)).doesNotContainKeys("kind", "prompt", "tool_name", "tool_call_id");
    }

    @Test
    void anImmutableCoreContextIsCopiedRatherThanLosingTheGuardrailKeys() {
        InterruptRequest original = new InterruptRequest();
        original.putExtraField("interrupt_id", "permission-2");
        original.setMessage("Permission approval required");
        original.getExtraFields().putAll(Map.of("tool_name", "bash"));

        InterruptRequest enriched = mapper(null).enrich(original, toolCall("bash", "call-1c"), ARGS);

        assertThat(enriched.getExtraFields()).containsEntry("tool_name", "bash")
                .containsKeys(PermissionAskInterruptMapper.INTERRUPT_KIND_KEY,
                        PermissionAskInterruptMapper.GUARDRAIL_ASK_KEY);
    }

    @Test
    void matchedRulesAreRecoveredAndSplitIntoTwoGroups() {
        PermissionEngine engine = new PermissionEngine(
                Map.of("enabled", true, "schema", "tiered_policy", "defaults", Map.of("*", "allow"),
                        "rules", List.of(Map.of("id", "git_push", "pattern", "git push *", "action", "ask",
                                "tools", List.of("bash")))),
                null, null, null);

        InterruptRequest enriched = mapper(engine).enrich(coreRequest(), toolCall("bash", "call-2"),
                Map.of("command", "git push origin main"));

        Map<String, Object> payload = payloadOf(enriched);
        // 投影成客户端可用的形状：规则标识 + 来源 + 引擎原串
        assertThat(payload.get("matched_rules")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.list(Map.class))
                .singleElement().satisfies(rule -> assertThat(rule).containsEntry("id", "git_push")
                        .containsEntry("source", "command_rule")
                        .hasEntrySatisfying("raw", raw -> assertThat(raw).asString().contains("git_push")));
        assertThat(payload.get("file_guard_hits")).isInstanceOf(List.class);
        assertThat(payload).containsEntry("decision", "ask");
    }

    @Test
    void aToolLevelHitIsProjectedAsTheToolItself() {
        PermissionEngine byTool = new PermissionEngine(
                Map.of("enabled", true, "schema", "tiered_policy", "defaults", Map.of("*", "allow"),
                        "tools", Map.of("bash", "ask")),
                null, null, null);

        Map<String, Object> payload = payloadOf(mapper(byTool).enrich(coreRequest(), toolCall("bash", "call-2b"),
                Map.of("command", "echo hi")));

        assertThat(payload.get("matched_rules")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.list(Map.class))
                .singleElement().satisfies(rule -> assertThat(rule).containsEntry("id", "bash")
                        .containsEntry("source", "tool"));
    }

    @Test
    void aFileGuardHitCarriesTheGuardedPath() {
        PermissionEngine withGuard = new PermissionEngine(
                EngineConfigTranslator.toSnapshot(ToolGuardrailConfig.builder().enabled(true).defaults("allow")
                        .fileGuard(List.of(new FileGuardConfig("/etc/shadow", "ask", "deny"))).build()),
                null, null, java.nio.file.Path.of("/tmp"));

        // 中断上下文里的 tool_name 是工具名的权威来源，这里必须是 read_file，否则重跑的是 bash
        Map<String, Object> payload = payloadOf(mapper(withGuard).enrich(coreRequest("read_file"),
                toolCall("read_file", "call-2c"), Map.of("file_path", "/etc/shadow")));

        assertThat(payload.get("file_guard_hits")).asInstanceOf(
                org.assertj.core.api.InstanceOfAssertFactories.list(Map.class))
                .singleElement().satisfies(hit -> assertThat(hit).containsEntry("path", "/etc/shadow")
                        .containsEntry("match", "prefix"));
        assertThat(payload).containsEntry("risk_hint", "high");
    }

    @Test
    void aRuleAboutThisCallGradesHighWhileAToolLevelDecisionGradesMedium() {
        // 分级按"决策来自哪里"：命中命令级规则是关于这次调用的事实，工具级则对该工具的每次调用都一样
        PermissionEngine byRule = new PermissionEngine(
                Map.of("enabled", true, "schema", "tiered_policy", "defaults", Map.of("*", "allow"),
                        "rules", List.of(Map.of("id", "git_push", "pattern", "git push *", "action", "ask",
                                "tools", List.of("bash")))),
                null, null, null);
        PermissionEngine byTool = new PermissionEngine(
                Map.of("enabled", true, "schema", "tiered_policy", "defaults", Map.of("*", "allow"),
                        "tools", Map.of("bash", "ask")),
                null, null, null);

        assertThat(payloadOf(mapper(byRule).enrich(coreRequest(), toolCall("bash", "call-6"),
                Map.of("command", "git push origin main")))).containsEntry("risk_hint", "high");
        // 用一条不触碰内置安全规则的命令，否则命中的是内置规则而非工具级决策
        Map<String, Object> benign = Map.of("command", "echo hi");
        assertThat(payloadOf(mapper(byTool).enrich(coreRequest(), toolCall("bash", "call-7"), benign)))
                .containsEntry("risk_hint", "medium");
    }

    @Test
    void aFailingEngineLeavesTheHitsEmptyInsteadOfBlockingTheConfirmation() {
        InterruptRequest enriched = mapper(null).enrich(coreRequest(), toolCall("bash", "call-3"), ARGS);

        Map<String, Object> payload = payloadOf(enriched);
        assertThat(payload.get("matched_rules")).isEqualTo(List.of());
        assertThat(payload.get("file_guard_hits")).isEqualTo(List.of());
        assertThat(enriched.getMessage()).isNotBlank();
    }

    @Test
    void theAskDecisionIsRecordedHereBecauseTheObserverNeverRuns() {
        mapper(null).enrich(coreRequest(), toolCall("bash", "call-4"), ARGS);

        assertThat(records).singleElement().satisfies(record -> {
            assertThat(record.getDecision()).isEqualTo(GuardrailDecision.ASK);
            assertThat(record.getToolCallId()).isEqualTo("call-4");
        });
    }

    @Test
    void aNullRequestIsReturnedUnchanged() {
        assertThat(mapper(null).enrich(null, toolCall("bash", "call-5"), ARGS)).isNull();
    }

    @Test
    void anAllowConfirmationProducesATargetedResumeInput() {
        ConfirmOutcome outcome = PermissionConfirmResume.accept(
                Map.of("action", "reject", "tool_call_id", "call-6", "feedback", "too risky"));

        assertThat(outcome).isInstanceOf(ConfirmOutcome.Proceed.class);
        Map<String, Object> inputs = outcome instanceof ConfirmOutcome.Proceed proceed
                ? proceed.resumeInputs() : Map.of();
        assertThat(inputs).containsOnlyKeys("call-6");
        assertThat(inputs.get("call-6")).isInstanceOfSatisfying(PermissionConfirmResponse.class, response -> {
            assertThat(response.isApproved()).isFalse();
            assertThat(response.getFeedback()).isEqualTo("too risky");
        });
    }

    @Test
    void cancelResumesTheCallAsARefusalThatEndsTheTask() {
        // 取消不另开通道：作为一次恢复送回，先是拒绝（core 才会清挂起状态、给调用补结果），再由 Rail 请求强制结束
        assertThat(PermissionConfirmResume.ACTIONS).containsExactly("allow", "reject", "cancel");
        ConfirmOutcome outcome = PermissionConfirmResume.accept(Map.of("action", "cancel", "tool_call_id", "call-7"));

        assertThat(outcome).isInstanceOf(ConfirmOutcome.Proceed.class);
        Map<String, Object> inputs = outcome instanceof ConfirmOutcome.Proceed proceed
                ? proceed.resumeInputs() : Map.of();
        assertThat(inputs.get("call-7")).isInstanceOfSatisfying(GuardrailCancelResponse.class, response -> {
            assertThat(response.isApproved()).isFalse();
            assertThat(response.getFeedback()).isEqualTo(GuardrailCancelResponse.CANCELLED_DEFAULT);
        });
    }

    @Test
    void anUnknownActionOrMissingToolCallIdIsNotActedOn() {
        assertThat(PermissionConfirmResume.accept(Map.of("action", "approve", "tool_call_id", "call-9")))
                .isInstanceOf(ConfirmOutcome.NotApplicable.class);
        assertThat(PermissionConfirmResume.accept(Map.of("action", "allow")))
                .isInstanceOf(ConfirmOutcome.NotApplicable.class);
        assertThat(PermissionConfirmResume.accept(Map.of())).isInstanceOf(ConfirmOutcome.NotApplicable.class);
        assertThat(PermissionConfirmResume.accept(null)).isInstanceOf(ConfirmOutcome.NotApplicable.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> payloadOf(InterruptRequest request) {
        return (Map<String, Object>) request.getExtraFields().get(PermissionAskInterruptMapper.GUARDRAIL_ASK_KEY);
    }

    private PermissionAskInterruptMapper mapper(PermissionEngine engine) {
        return new PermissionAskInterruptMapper(engine, records::add, RiskHintResolver.defaults());
    }

    private static InterruptRequest coreRequest() {
        return coreRequest("bash");
    }

    private static InterruptRequest coreRequest(String toolName) {
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("tool_name", toolName);
        InterruptRequest request = new InterruptRequest();
        request.putExtraField("interrupt_id", "permission-1");
        request.setMessage("Permission approval required");
        request.getExtraFields().putAll(context);
        request.setPayloadSchema(Map.of("approved", Map.of("type", "boolean")));
        return request;
    }

    private static ToolCall toolCall(String name, String id) {
        ToolCall toolCall = new ToolCall();
        toolCall.setId(id);
        toolCall.setName(name);
        toolCall.setArguments("{\"command\":\"rm -rf /tmp/x\"}");
        return toolCall;
    }
}
