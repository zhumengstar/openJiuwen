/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.client.transport.a2a;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.openjiuwen.client.api.ErrorCodes;
import com.openjiuwen.client.api.InvocationMode;
import com.openjiuwen.client.api.TaskState;
import com.openjiuwen.client.api.ToolConfirmation;
import com.openjiuwen.client.transport.spi.TransportProvider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-041 中断识别与确认续发编码测试。
 *
 * @since 2026-09-17
 */
class A2aJsonCodecConfirmationTest {
    private final A2aJsonCodec codec = new A2aJsonCodec(A2aHttpTestSupport.MAPPER);

    @Test
    void mapsGuardrailAskIntoConfirmation() {
        A2aJsonCodec.Frame frame = parse(statusUpdate(ConfirmationWire.edpaInterrupt("call_1", "high")));

        assertEquals(TaskState.INPUT_REQUIRED, frame.state());
        A2aJsonCodec.Interrupt it = frame.firstInterrupt().orElseThrow();
        assertEquals(A2aJsonCodec.Kind.TOOL_PERMISSION_ASK, it.kind());
        assertTrue(it.diagnostics().isEmpty());
        ToolConfirmation c = it.confirmation();
        assertEquals("call_1", c.toolCallId());
        assertEquals("bash", c.toolName());
        assertEquals("sudo rm -rf /tmp/x", c.commandSummary());
        assertEquals(List.of(new ToolConfirmation.RuleHit("shell_privilege_escalation", "builtin",
                "tiered_policy:builtin:builtin[shell_privilege_escalation]")), c.matchedRules());
        assertEquals(List.of(new ToolConfirmation.FileGuardHit("/etc/hosts", "prefix", "file_guard:prefix:/etc/hosts")),
                c.fileGuardHits());
        assertEquals("ask", c.decision());
        assertEquals(ToolConfirmation.RiskLevel.HIGH, c.riskLevel());
        assertEquals(List.of(ToolConfirmation.ConfirmAction.RESUME, ToolConfirmation.ConfirmAction.REJECT,
                ToolConfirmation.ConfirmAction.CANCEL), c.actions());
        assertTrue(c.deadline().isEmpty());
        assertEquals(List.of(c), frame.confirmations());
    }

    @Test
    void readsFieldsFromCoreInteractionPayloadWhenNotFlattened() {
        String nested = "{\"type\":\"__interaction__\",\"index\":0,\"payload\":{\"id\":\"call_9\",\"value\":"
                + ConfirmationWire.edpaInterrupt("call_9", "medium") + "}}";
        ToolConfirmation c = parse(statusUpdate(nested)).firstInterrupt().orElseThrow().confirmation();
        assertEquals("call_9", c.toolCallId());
        assertEquals(ToolConfirmation.RiskLevel.MEDIUM, c.riskLevel());
    }

    @Test
    void parsesEveryItemOfAnInterruptBatch() {
        String batch = "{\"type\":\"__interaction__\",\"message\":\"interaction batch\",\"items\":["
                + ConfirmationWire.edpaInterrupt("call_a", "high") + ","
                + ConfirmationWire.edpaInterrupt("call_b", "medium") + "]}";
        A2aJsonCodec.Frame frame = parse(statusUpdate(batch));

        assertEquals(2, frame.interrupts().size());
        assertEquals(List.of("call_a", "call_b"),
                frame.confirmations().stream().map(ToolConfirmation::toolCallId).toList());
    }

    @Test
    void missingFieldRejectsPayloadButEmptyArraysAreFine() {
        ObjectNode interrupt = object(readJson(ConfirmationWire.edpaInterrupt("call_1", "high")));
        ObjectNode ask = askOf(interrupt);
        ask.putArray("matched_rules");
        ask.putArray("file_guard_hits");
        ToolConfirmation empty = parse(statusUpdate(interrupt.toString())).firstInterrupt().orElseThrow()
                .confirmation();
        assertTrue(empty.matchedRules().isEmpty());

        ask.remove("decision");
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt.toString())).firstInterrupt().orElseThrow();
        assertEquals(A2aJsonCodec.Kind.TOOL_PERMISSION_ASK, it.kind());
        assertNull(it.confirmation());
        assertEquals(ErrorCodes.CONFIRMATION_PAYLOAD_INVALID, it.diagnostics().get(0).code());
        assertTrue(it.diagnostics().get(0).message().contains("decision"));
    }

    @Test
    void mistypedFieldRejectsPayload() {
        ObjectNode interrupt = object(readJson(ConfirmationWire.edpaInterrupt("call_1", "high")));
        askOf(interrupt).put("matched_rules", "tools.bash");
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt.toString())).firstInterrupt().orElseThrow();
        assertNull(it.confirmation());
        assertEquals(ErrorCodes.CONFIRMATION_PAYLOAD_INVALID, it.diagnostics().get(0).code());
    }

    @Test
    void unknownRiskAndActionsDegradeWithDiagnostics() {
        ObjectNode interrupt = object(readJson(ConfirmationWire.edpaInterrupt("call_1", "critical")));
        ObjectNode ask = askOf(interrupt);
        ask.putArray("actions").add("allow").add("snooze");
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt.toString())).firstInterrupt().orElseThrow();

        assertEquals(ToolConfirmation.RiskLevel.UNKNOWN, it.confirmation().riskLevel());
        assertEquals(List.of(ToolConfirmation.ConfirmAction.RESUME), it.confirmation().actions());
        assertEquals(2, it.diagnostics().size());

        ask.putArray("actions").add("snooze");
        A2aJsonCodec.Interrupt none = parse(statusUpdate(interrupt.toString())).firstInterrupt().orElseThrow();
        assertNull(none.confirmation());
        assertTrue(none.diagnostics().stream().anyMatch(d -> d.message().contains("no recognised action")));
    }

    @Test
    void unknownKindIsNeverAClientTool() {
        String interrupt = "{\"toolCallId\":\"call_1\",\"toolName\":\"bash\","
                + "\"context\":{\"_interrupt_kind\":\"a2a_delegate\"}}";
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt)).firstInterrupt().orElseThrow();
        assertEquals(A2aJsonCodec.Kind.UNSUPPORTED, it.kind());
        assertTrue(it.validResumeTarget());
        assertEquals(ErrorCodes.INTERRUPT_KIND_UNSUPPORTED, it.diagnostics().get(0).code());
    }

    @Test
    void undeclaredKindStaysClientTool() {
        String interrupt = "{\"toolCallId\":\"call_1\",\"toolName\":\"local.echo\"}";
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt)).firstInterrupt().orElseThrow();
        assertEquals(A2aJsonCodec.Kind.CLIENT_TOOL, it.kind());
        assertNull(it.confirmation());
        assertTrue(it.diagnostics().isEmpty());
    }

    @Test
    void nonNumericDeadlineMeansNoDeadline() {
        for (String wire : List.of("null", "\"soon\"", "\"\"")) {
            String interrupt = "{\"toolCallId\":\"call_1\",\"toolName\":\"local.echo\",\"deadlineMs\":"
                    + wire + "}";
            A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt)).firstInterrupt().orElseThrow();
            assertEquals(A2aJsonCodec.Kind.CLIENT_TOOL, it.kind());
            assertNull(it.deadlineMs(), "deadlineMs=" + wire + " must not become 0");
        }
    }

    @Test
    void numericDeadlineIsKept() {
        String interrupt = "{\"toolCallId\":\"call_1\",\"toolName\":\"local.echo\",\"deadlineMs\":30000}";
        assertEquals(30000L, parse(statusUpdate(interrupt)).firstInterrupt().orElseThrow().deadlineMs());
    }

    @Test
    void askWithoutToolCallIdHasNoResumeTarget() {
        String interrupt = "{\"toolName\":\"bash\",\"context\":{\"_interrupt_kind\":\"tool_permission_ask\"}}";
        A2aJsonCodec.Interrupt it = parse(statusUpdate(interrupt)).firstInterrupt().orElseThrow();
        assertEquals(A2aJsonCodec.Kind.TOOL_PERMISSION_ASK, it.kind());
        assertFalse(it.validResumeTarget());
        assertNull(it.confirmation());
    }

    @Test
    void confirmationResumeCarriesDataPartOnTheSameTask() {
        Map<String, Object> confirm = new LinkedHashMap<>();
        confirm.put("action", "reject");
        confirm.put("tool_call_id", "call_1");
        confirm.put("feedback", "不允许");
        TransportProvider.ResumeCommand cmd = new TransportProvider.ResumeCommand("inv-1", "task-1", "msg-1",
                "call_1", "reject", InvocationMode.STREAMING, List.of(), null, "ctx-1",
                TransportProvider.ResumeDelivery.EXISTING_STREAM, confirm);

        JsonNode message = codec.buildResume(cmd).path("params").path("message");
        assertEquals("task-1", message.path("taskId").asText());
        assertEquals("ctx-1", message.path("contextId").asText());
        assertEquals("msg-1", message.path("messageId").asText());
        JsonNode parts = message.path("parts");
        assertEquals(2, parts.size());
        assertEquals("reject", parts.get(0).path("text").asText());
        assertTrue(parts.get(0).path("metadata").isMissingNode(), "confirmation is located by tool_call_id");
        assertEquals(readJson("{\"action\":\"reject\",\"tool_call_id\":\"call_1\",\"feedback\":\"不允许\"}"),
                parts.get(1).path("data").path("guardrail_confirm"));
    }

    @Test
    void plainResumeIsUnchanged() {
        TransportProvider.ResumeCommand cmd = new TransportProvider.ResumeCommand("inv-1", "task-1", "msg-1",
                "call_1", "result", InvocationMode.STREAMING, List.of(), null, "ctx-1");
        JsonNode parts = codec.buildResume(cmd).path("params").path("message").path("parts");
        assertEquals(1, parts.size());
        assertEquals("call_1", parts.get(0).path("metadata").path("toolCallId").asText());
    }

    private A2aJsonCodec.Frame parse(String result) {
        return codec.parseFrame(readJson(result)).orElseThrow();
    }

    private static ObjectNode object(JsonNode node) {
        if (node instanceof ObjectNode object) {
            return object;
        }
        throw new AssertionError("expected a JSON object: " + node);
    }

    private static ObjectNode askOf(ObjectNode interrupt) {
        return object(interrupt.path("context").path("guardrail_ask"));
    }

    private static JsonNode readJson(String json) {
        try {
            return A2aHttpTestSupport.MAPPER.readTree(json);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static String statusUpdate(String interrupt) {
        return "{\"statusUpdate\":{\"taskId\":\"task-1\",\"contextId\":\"ctx-1\",\"status\":{"
                + "\"state\":\"TASK_STATE_INPUT_REQUIRED\",\"message\":{\"role\":\"ROLE_AGENT\","
                + "\"parts\":[{\"text\":\"工具 bash 请求确认\"}],\"metadata\":{\"_interrupt\":" + interrupt + "}}}}}";
    }
}
