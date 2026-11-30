/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.config.EngineConfigTranslator;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.foundation.llm.schema.ToolMessage;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Gate that rejects tool calls outside the host-supplied allowed-tools list.
 *
 * <p>Two failure regimes, deliberately different. Against the list the gate is closed: a tool the
 * list does not name is rejected without reaching policy evaluation. Against the list's own
 * availability it is open: when the snapshot supplier throws, returns null, or returns a malformed
 * entry, the gate logs a warning and passes the call through to the permission engine rather than
 * rejecting every tool call in the process. Blocking everything on a configuration read failure
 * trades a security gain that does not exist — the permission engine still judges the call — for a
 * total outage. The engine's own snapshot handling is the backstop.</p>
 *
 * <p>Runs first in the guardrail chain, ahead of the permission engine, so an unlisted tool never
 * reaches policy evaluation. It extends {@link AgentRail} directly rather than the interrupt base
 * rail because that base gates its callback on a registered tool-name set, which is the wrong
 * direction for a whitelist: the calls that must be rejected are exactly the ones not registered.
 * Rejection reuses the same context effects the core rails use, so the loop and the model see an
 * ordinary refused tool call.</p>
 *
 * <p>Not this rail's job: permission evaluation, interrupt generation, task state writes.</p>
 *
 * @since 0.1.1
 */
public class AllowedToolsGateRail extends AgentRail {
    /** Snapshot key holding the allowed tool names; defined once by the translator that writes it. */
    public static final String ALLOWED_TOOLS_KEY = EngineConfigTranslator.ALLOWED_TOOLS_KEY;

    /** Matched-rule value reported for a short-circuit rejection. */
    public static final String MATCHED_RULE = "allowed_tools";

    /**
     * Context marker set when this rail short-circuits a call.
     *
     * <p>The decision observer reads it to avoid recording a second summary for a rejection this
     * rail has already reported.</p>
     */
    public static final String SHORT_CIRCUIT_MARKER_KEY = "_guardrail_short_circuit";

    private static final Logger LOGGER = LoggerFactory.getLogger(AllowedToolsGateRail.class);

    private static final String SKIP_TOOL_KEY = "_skip_tool";

    private static final String DENIED_PREFIX = "[PERMISSION_DENIED] ";

    private static final Set<String> SHELL_TOOL_ALIASES = Set.of("bash", "mcp_exec_command", "create_terminal");

    private final Supplier<Map<String, Object>> snapshotSupplier;

    private final GuardrailAuditListener listener;

    /**
     * Creates the gate rail.
     *
     * @param snapshotSupplier supplies the current permissions snapshot, typically bound to the
     *        host permission extension point; read on every call, never cached
     * @param listener audit listener for short-circuit rejections; null becomes a no-op
     * @since 0.1.1
     */
    public AllowedToolsGateRail(Supplier<Map<String, Object>> snapshotSupplier, GuardrailAuditListener listener) {
        this.snapshotSupplier = snapshotSupplier;
        this.listener = listener == null ? GuardrailAuditListener.noop() : listener;
        setPriority(ToolGuardrailPriorities.ALLOWED_TOOLS_GATE);
    }

    /**
     * Rejects the call when the tool is absent from a non-empty allowed-tools list.
     *
     * @param ctx callback context
     * @since 0.1.1
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs)) {
            return;
        }
        ToolCallInputs inputs = (ToolCallInputs) ctx.getInputs();
        // No resume special case: agent-core replays the whole callback chain on every resume, and
        // this judgement is idempotent — a tool that passed the list once passes it again. Skipping
        // the replay would buy nothing and would hide the fact that the chain is re-entered.
        List<String> allowedTools = readAllowedTools();
        if (allowedTools.isEmpty()) {
            return;
        }
        ToolCall toolCall = (ToolCall.class.cast(inputs.getToolCall()));
        String rawName = toolCall != null ? toolCall.getName() : inputs.getToolName();
        String toolName = normalizeToolName(rawName);
        if (allowedTools.contains(toolName)) {
            return;
        }
        applyShortCircuitReject(ctx, inputs, toolCall, toolName);
    }


    /**
     * Reads the allowed-tools list from the current snapshot.
     *
     * <p>An absent key, an empty list, an unusable snapshot or a failing supplier all mean "no
     * whitelist constraint": the call passes through to the permission engine. An observability
     * component must not escalate its own failure into a business block.</p>
     *
     * @return allowed tool names, empty when unconstrained
     * @since 0.1.1
     */
    private List<String> readAllowedTools() {
        Map<String, Object> snapshot;
        try {
            snapshot = snapshotSupplier == null ? null : snapshotSupplier.get();
        } catch (RuntimeException e) {
            LOGGER.warn("Permissions snapshot unavailable, allowed-tools gate passes through: {}", e.getMessage());
            return List.of();
        }
        if (snapshot == null || !(snapshot.get(ALLOWED_TOOLS_KEY) instanceof List<?> rawList)) {
            return List.of();
        }
        List<String> allowedTools = new ArrayList<>(rawList.size());
        for (Object entry : rawList) {
            if (entry instanceof String name && !name.isBlank()) {
                allowedTools.add(normalizeToolName(name));
            }
        }
        return allowedTools;
    }

    /**
     * Collapses shell tool aliases exactly as agent-core does.
     *
     * <p>Keeping the two normalizations identical prevents the same shell tool from being judged
     * differently by the gate and by the permission engine.</p>
     *
     * @param rawName tool name as seen on the call
     * @return normalized tool name
     * @since 0.1.1
     */
    private String normalizeToolName(String rawName) {
        if (rawName == null) {
            return "";
        }
        return SHELL_TOOL_ALIASES.contains(rawName) ? "bash" : rawName;
    }

    /**
     * Skips execution and hands the model a denial message.
     *
     * @param ctx callback context
     * @param inputs tool call inputs of this callback
     * @param toolCall current tool call, may be null
     * @param toolName normalized tool name
     * @since 0.1.1
     */
    private void applyShortCircuitReject(AgentCallbackContext ctx, ToolCallInputs inputs, ToolCall toolCall,
            String toolName) {
        String message = DENIED_PREFIX + "Tool '" + toolName + "' is not in the allowed tools list.";
        String toolCallId = toolCall != null ? toolCall.getId() : "";
        ctx.getExtra().put(SKIP_TOOL_KEY, Boolean.TRUE);
        ctx.getExtra().put(SHORT_CIRCUIT_MARKER_KEY, Boolean.TRUE);
        inputs.setToolResult(message);
        inputs.setToolMsg(ToolMessage.builder().content(message).toolCallId(toolCallId).build());
        LOGGER.info("Allowed-tools gate rejected tool '{}' (toolCallId={})", toolName, toolCallId);
        emit(new GuardrailDecisionRecord(GuardrailDecision.SHORT_CIRCUIT_DENY, toolName, toolCallId, MATCHED_RULE,
                System.currentTimeMillis()));
    }

    private void emit(GuardrailDecisionRecord record) {
        try {
            listener.onDecision(record);
        } catch (RuntimeException e) {
            LOGGER.warn("Guardrail audit listener failed for {}: {}", record, e.getMessage());
        }
    }
}
