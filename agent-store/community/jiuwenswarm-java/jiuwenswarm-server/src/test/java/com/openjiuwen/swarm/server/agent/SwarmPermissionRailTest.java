/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.ToolInterruptException;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

class SwarmPermissionRailTest {
    @TempDir
    Path workspace;

    @Test
    void ordinaryChatTextIsNeitherApprovalNorRejection() {
        var rail = new SwarmPermissionRail(Map.of("enabled", true, "tools", Map.of("bash", "ask")), workspace);
        var callback = callbackContextOf(context("printf ok", "please continue coding"));
        rail.beforeToolCall(callback);
        assertThat(callback.isRejected()).isFalse();
        assertThat(callback.get("tool_result")).isInstanceOf(ToolInterruptException.class);
    }

    @Test
    void defaultModeAsksForBashAndReportsSpecificRisks() {
        SwarmPermissionRail rail = new SwarmPermissionRail(Map.of(
                "enabled", true, "defaults", Map.of("*", "allow"), "tools", Map.of("bash", "ask")),
                workspace);
        AgentCallbackContext context = context("npm install && ./build.sh", null);

        var callback = callbackContextOf(context);
        rail.beforeToolCall(callback);
        assertThat(callback.get("_skip_tool")).isEqualTo(true);
        assertThat(callback.get("tool_result")).isInstanceOf(ToolInterruptException.class)
                .satisfies(error -> assertThat((Map<Object, Object>) ((ToolInterruptException) error).getRequest().getExtraFields().get("context"))
                        .containsEntry("tool_name", "bash")
                        .extracting("risk_categories").asString()
                        .contains("dependency_install", "network_access", "script_execution"));
    }

    @Test
    void parsesJsonStringArgumentsFromProductionToolCalls() {
        SwarmPermissionRail rail = new SwarmPermissionRail(Map.of(
                "enabled", true, "defaults", Map.of("*", "allow"), "tools", Map.of("bash", "ask")),
                workspace);
        AgentCallbackContext context = contextWithArgs(
                "{\"command\":\"npm install\",\"call_goal\":\"install dependencies\"}", null);

        var callback = callbackContextOf(context);
        rail.beforeToolCall(callback);
        assertThat(callback.get("_skip_tool")).isEqualTo(true);
        assertThat(callback.get("tool_result")).isInstanceOf(ToolInterruptException.class)
                .satisfies(error -> assertThat((Map<Object, Object>) ((ToolInterruptException) error).getRequest().getExtraFields().get("context"))
                        .containsEntry("tool_name", "bash"));
    }

    @Test
    void fullAccessAllowsOrdinaryBashButCannotApproveSudo() {
        SwarmPermissionRail rail = new SwarmPermissionRail(Map.of("enabled", false), workspace);
        AgentCallbackContext ordinary = context("printf ok", null);
        com.openjiuwen.harness.rails.CallbackContext ordinaryBridge =
                callbackContextOf(ordinary);
        rail.beforeToolCall(ordinaryBridge);
        assertThat(ordinaryBridge.isRejected()).isFalse();

        AgentCallbackContext forbidden = context("sudo apt-get install jq", true);
        com.openjiuwen.harness.rails.CallbackContext forbiddenBridge =
                callbackContextOf(forbidden);
        rail.beforeToolCall(forbiddenBridge);
        assertThat(forbiddenBridge.isRejected()).isTrue();
        assertThat(forbiddenBridge.getRejectionMessage()).contains("privilege escalation");
    }

    @Test
    void acceptsCoreInteractiveInputOnlyForThePendingCall() {
        var rail = new SwarmPermissionRail(Map.of("enabled", true,
                "tools", Map.of("bash", "ask")), workspace);
        var input = new com.openjiuwen.core.session.interaction.InteractiveInput();
        input.setUserInputs(Map.of("call-command", "approve"));
        var callback = callbackContextOf(context("printf ok", null));
        callback.put("_resume_user_input", input);
        rail.beforeToolCall(callback);
        assertThat(callback.isRejected()).isFalse();
        assertThat(callback.get("_skip_tool")).isNull();
        input.setUserInputs(Map.of("different-call", "approve"));
        var unrelated = callbackContextOf(context("printf ok", null));
        unrelated.put("_resume_user_input", input);
        rail.beforeToolCall(unrelated);
        assertThat(unrelated.get("_skip_tool")).isEqualTo(true);
    }

    @Test
    void approvalIsBoundToCallIdAndCannotOverrideDeny() {
        var rail = new SwarmPermissionRail(Map.of("enabled", true,
                "tools", Map.of("bash", "ask")), workspace);
        var approved = callbackContextOf(context("bash -c 'echo ok'", "approve"));
        rail.beforeToolCall(approved);
        assertThat(approved.get("_skip_tool")).isNull();
        var denied = callbackContextOf(context("bash -c 'echo ok'", "reject"));
        rail.beforeToolCall(denied);
        assertThat(denied.isRejected()).isTrue();
        var unrelated = callbackContextOf(context("bash -c 'echo ok'", null));
        unrelated.put("_resume_user_input", Map.of("another-call", "approve"));
        rail.beforeToolCall(unrelated);
        assertThat(unrelated.get("_skip_tool")).isEqualTo(true);
        var denyRail = new SwarmPermissionRail(Map.of("enabled", true,
                "tools", Map.of("bash", "deny")), workspace);
        denyRail.beforeToolCall(approved);
        assertThat(approved.isRejected()).isTrue();
    }

    @Test
    void disabledPolicyDoesNotInterruptBashOnTheRuntimeDispatchPath() {
        // The real dispatch binds BaseInterruptRail.beforeToolCall(AgentCallbackContext);
        // the rail must bridge to its harness gating instead of falling through to the
        // default always-interrupt resolver, or `permissions.enabled=false` is dead code.
        var rail = new SwarmPermissionRail(Map.of("enabled", false), workspace);
        AgentCallbackContext context = context("printf ok", null);

        rail.beforeToolCall(context);

        assertThat(context.getExtra().get("_skip_tool")).isNull();
        assertThat(context.getExtra().get("tool_result")).isNull();
    }

    @Test
    void enabledPolicyStillInterruptsBashOnTheRuntimeDispatchPath() {
        var rail = new SwarmPermissionRail(Map.of(
                "enabled", true, "defaults", Map.of("*", "allow"), "tools", Map.of("bash", "ask")),
                workspace);
        AgentCallbackContext context = contextWithArgs(
                "{\"command\":\"npm install && ./build.sh\"}", null);

        // The evaluation framework surfaces the ask decision as a tool interruption.
        assertThatThrownBy(() -> rail.beforeToolCall(context))
                .isInstanceOf(ToolInterruptException.class)
                .satisfies(error -> assertThat(((ToolInterruptException) error).getRequest().getExtraFields()
                        .get("context")).asString().contains("bash"));
    }

    /** Bridge a runtime context into the harness CallbackContext the rail consumes. */
    private static com.openjiuwen.harness.rails.CallbackContext callbackContextOf(AgentCallbackContext context) {
        java.util.LinkedHashMap<String, Object> values = new java.util.LinkedHashMap<>();
        if (context.getInputs() instanceof ToolCallInputs inputs) {
            values.put("tool_call", inputs.getToolCall());
            values.put("tool_name", inputs.getToolName());
            values.put("tool_args", inputs.getToolArgs());
            values.put("tool_result", inputs.getToolResult());
            values.put("tool_msg", inputs.getToolMsg());
        }
        if (context.getExtra() != null) {
            values.putAll(context.getExtra());
        }
        return new com.openjiuwen.harness.rails.CallbackContext(null, values);
    }

    private static AgentCallbackContext context(String command, Object approval) {
        return context(Map.of("command", command), approval);
    }

    private static AgentCallbackContext contextWithArgs(String arguments, Object approval) {
        return context(arguments, approval);
    }

    private static AgentCallbackContext context(Object arguments, Object approval) {
        ToolCall toolCall = ToolCall.builder().id("call-command").name("bash")
                .arguments(arguments instanceof String value ? value : "{\"command\":\"test\"}").build();
        ToolCallInputs inputs = new ToolCallInputs();
        inputs.setToolCall(toolCall);
        inputs.setToolName("bash");
        inputs.setToolArgs(arguments);
        Map<String, Object> extra = new HashMap<>();
        if (approval != null) {
            extra.put("_resume_user_input", Map.of("call-command", approval));
        }
        return AgentCallbackContext.builder().inputs(inputs).extra(extra).build();
    }
}
