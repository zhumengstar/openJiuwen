/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.AgentRail;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.Set;

/**
 * Read-only observer that turns guardrail outcomes into audit summaries.
 *
 * <p>Registered just below the permission rail so it runs immediately after a decision has been
 * applied to the callback context. It reads the skip marker and the result text to classify the
 * outcome, then delivers a summary to the host listener. It never rewrites a decision, tool
 * arguments or results, and never raises an interrupt.</p>
 *
 * <p>ASK is not observable here: that decision throws a tool interrupt, which ends the callback
 * chain before this rail runs. The ASK generation record is written by the host interrupt mapper
 * and the ASK terminal record by the runtime, so this module produces no duplicate.</p>
 *
 * @since 0.1.1
 */
public class GuardrailDecisionObserverRail extends AgentRail {
    private static final Logger LOGGER = LoggerFactory.getLogger(GuardrailDecisionObserverRail.class);

    private static final String SKIP_TOOL_KEY = "_skip_tool";

    private static final String DENIED_PREFIX = "[PERMISSION_DENIED] ";

    private static final Set<String> SHELL_TOOL_ALIASES = Set.of("bash", "mcp_exec_command", "create_terminal");

    private final GuardrailAuditListener listener;

    private final PermissionEngineEnricher enricher;

    /**
     * Creates the observer rail.
     *
     * @param listener audit listener; null becomes a no-op
     * @param enricher optional ALLOW matched-rule enricher; null keeps the field empty
     * @since 0.1.1
     */
    public GuardrailDecisionObserverRail(GuardrailAuditListener listener, PermissionEngineEnricher enricher) {
        this.listener = listener == null ? GuardrailAuditListener.noop() : listener;
        this.enricher = enricher;
        setPriority(ToolGuardrailPriorities.DECISION_OBSERVER);
    }

    /**
     * Observes the decision left on the context by the guardrail chain.
     *
     * @param ctx callback context
     * @since 0.1.1
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (!(ctx.getInputs() instanceof ToolCallInputs)) {
            return;
        }
        Map<String, Object> extra = ctx.getExtra();
        if (extra != null && Boolean.TRUE.equals(extra.get(AllowedToolsGateRail.SHORT_CIRCUIT_MARKER_KEY))) {
            return;
        }
        ToolCallInputs inputs = (ToolCallInputs) ctx.getInputs();
        ToolCall toolCall = (ToolCall.class.cast(inputs.getToolCall()));
        String rawName = toolCall != null ? toolCall.getName() : inputs.getToolName();
        String toolName = normalizeToolName(rawName);
        String toolCallId = toolCall != null ? toolCall.getId() : "";
        boolean isSkipped = extra != null && Boolean.TRUE.equals(extra.get(SKIP_TOOL_KEY));
        GuardrailDecision decision = isSkipped ? GuardrailDecision.DENY : GuardrailDecision.ALLOW;
        String matchedRule = isSkipped ? parseMatchedRule(inputs.getToolResult())
                : enrichAllowedRule(toolName, inputs.getToolArgs());
        emit(new GuardrailDecisionRecord(decision, toolName, toolCallId, matchedRule, System.currentTimeMillis()));
    }

    /**
     * Extracts the rule name from a denial payload.
     *
     * @param toolResult result the permission rail placed on the context
     * @return rule text after the denial prefix, empty when the payload has another shape
     * @since 0.1.1
     */
    private String parseMatchedRule(Object toolResult) {
        if (toolResult instanceof String text && text.startsWith(DENIED_PREFIX)) {
            return text.substring(DENIED_PREFIX.length()).trim();
        }
        return "";
    }

    private String enrichAllowedRule(String toolName, Object toolArgs) {
        if (enricher == null) {
            return "";
        }
        try {
            String matchedRule = enricher.matchedRuleFor(toolName, toolArgs);
            return matchedRule == null ? "" : matchedRule;
        } catch (RuntimeException e) {
            LOGGER.warn("Allow-decision enrichment failed for tool '{}': {}", toolName, e.getMessage());
            return "";
        }
    }

    private String normalizeToolName(String rawName) {
        if (rawName == null) {
            return "";
        }
        return SHELL_TOOL_ALIASES.contains(rawName) ? "bash" : rawName;
    }

    private void emit(GuardrailDecisionRecord record) {
        try {
            listener.onDecision(record);
        } catch (RuntimeException e) {
            LOGGER.warn("Guardrail audit listener failed for {}: {}", record, e.getMessage());
        }
    }
}
