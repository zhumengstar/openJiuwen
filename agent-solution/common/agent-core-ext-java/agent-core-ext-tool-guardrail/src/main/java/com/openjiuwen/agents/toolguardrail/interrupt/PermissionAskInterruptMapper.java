/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import com.openjiuwen.agents.toolguardrail.audit.GuardrailAuditListener;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecision;
import com.openjiuwen.agents.toolguardrail.audit.GuardrailDecisionRecord;
import com.openjiuwen.agents.toolguardrail.rail.RiskHintResolver;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.interrupt.InterruptRequest;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.PermissionResult;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Shapes the confirmation interrupt a host and runtime can act on.
 *
 * <p>The split follows what every other interrupt kind already does: what the client has to read
 * as data goes into {@code context} under one key, and {@code message} stays human-readable text.
 * {@code client_tool} puts its arguments in {@code context.arguments}; this kind puts the
 * confirmation content in {@code context.guardrail_ask}.</p>
 *
 * <p>Three reasons it does not go into {@code message}. The runtime lifts that field into the
 * status message's text part, so a client rendering it generically would show raw payload to a
 * person. When several tool calls interrupt in the same round the adapter rewrites the outer
 * message to a fixed literal and moves each interrupt under {@code items[i]}, so a payload in
 * {@code message} splits the client's read path in two while {@code items[i].context} sits exactly
 * where the single-interrupt case does. And a client that dispatches on the kind key can then read
 * an object directly instead of parsing text.</p>
 *
 * <p>Matched rules are not in core's interrupt request, so they are recovered by re-running the
 * pure decision function against the same snapshot. ASK is a low-frequency branch; that one extra
 * evaluation buys complete hit information for the audit trail and the confirmation UI.</p>
 *
 * <p>Not this class's job: deciding, writing task state, producing trace identity.</p>
 *
 * @since 0.1.1
 */

public class PermissionAskInterruptMapper {
    /** Interrupt kind of a tool permission confirmation; a cross-module contract value. */
    public static final String TOOL_PERMISSION_ASK = "tool_permission_ask";

    /**
     * Context key every interrupt kind uses to announce itself.
     *
     * <p>The runtime passes it through without parsing; a client dispatches on it before deciding
     * how to read the payload. Without it a client would have to try parsing every interrupt's
     * message and could not tell "parse failed" apart from "different interrupt kind".</p>
     */
    public static final String INTERRUPT_KIND_KEY = "_interrupt_kind";

    /**
     * Context key carrying the confirmation content.
     *
     * <p>One key holding one object, the same shape {@code client_tool} uses for
     * {@code context.arguments}. The runtime passes {@code context} through without parsing, so the
     * payload's fields can change without touching it.</p>
     */
    public static final String GUARDRAIL_ASK_KEY = "guardrail_ask";

    private static final Logger LOGGER = LoggerFactory.getLogger(PermissionAskInterruptMapper.class);

    /** The engine joins the tiered-policy hit and the file-guard hit with a pipe; split on the same rule. */
    private static final String MATCHED_RULE_SEPARATOR = "\\|";

    private static final String FILE_GUARD_PREFIX = "file_guard";

    private static final List<String> SHELL_ARG_KEYS = List.of("command", "cmd");

    private final PermissionEngine engine;

    private final GuardrailAuditListener listener;

    private final RiskHintResolver riskHints;

    /**
     * Creates the mapper.
     *
     * @param engine engine built from the same snapshot, used to recover matched rules; may be null
     * @param listener audit listener receiving the ASK decision record
     * @param riskHints risk grading source
     */
    public PermissionAskInterruptMapper(PermissionEngine engine, GuardrailAuditListener listener,
            RiskHintResolver riskHints) {
        this.engine = engine;
        this.listener = listener == null ? GuardrailAuditListener.noop() : listener;
        this.riskHints = riskHints == null ? RiskHintResolver.defaults() : riskHints;
    }

    /**
     * Enriches core's confirmation interrupt request with the guardrail context.
     *
     * <p>Enriched in place: two keys are added to {@code context} and {@code message} is replaced
     * with the prompt. Every other field and context key core wrote survives untouched, so a new
     * field on the interrupt request needs no change here.</p>
     *
     * @param original the request core built for this interrupt (fresh per interrupt, not shared)
     * @param toolCall the tool call awaiting confirmation
     * @param toolArgs the arguments the decision was made on; must be the same map the engine saw,
     *        otherwise the recovered rules would describe a different invocation
     * @return the enriched request; a null input is returned unchanged
     */
    public InterruptRequest enrich(InterruptRequest original, ToolCall toolCall, Map<String, Object> toolArgs) {
        if (original == null) {
            return original;
        }
        AskShape shape = shape(original, toolCall, toolArgs);
        // In place, not rebuilt: rebuilding copies field by field, so a field agent-core adds later
        // would be dropped on this path only — visible solely on the confirmation branch, which makes
        // it expensive to trace. Mutating leaves everything else, context included, untouched.
        original.putExtraField(INTERRUPT_KIND_KEY, TOOL_PERMISSION_ASK);
        original.putExtraField(GUARDRAIL_ASK_KEY, shape.payload());
        original.setMessage(shape.prompt());
        return original;
    }

    /**
     * Builds the prompt and the client-facing confirmation payload.
     *
     * <p>Both come out of one call because the prompt is derived from the matched rules, and
     * recovering those runs the engine again; splitting this in two would evaluate twice.</p>
     *
     * @param original core's request, source of the already known tool name
     * @param toolCall the tool call awaiting confirmation
     * @param toolArgs the arguments the decision was made on
     * @return the prompt for {@code message} and the object for {@code context.guardrail_ask}
     */
    public AskShape shape(InterruptRequest original, ToolCall toolCall, Map<String, Object> toolArgs) {
        String toolName = resolveToolName(original, toolCall);
        String toolCallId = toolCall == null || toolCall.getId() == null ? "" : toolCall.getId();
        Map<String, Object> args = toolArgs == null ? Map.of() : toolArgs;

        List<String> matchedRules = new ArrayList<>();
        List<String> fileGuardHits = new ArrayList<>();
        splitMatchedRule(recoverMatchedRule(toolName, args), matchedRules, fileGuardHits);

        // Deliberately absent: the interrupt kind, which context._interrupt_kind already carries;
        // the prompt, which goes to message; and the tool name and call id, which the interrupt
        // request exposes as first-class fields. A second copy of any of them would give a client
        // two sources for one fact.
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("command_summary", commandSummary(args));
        payload.put("matched_rules", MatchedRuleProjection.rules(matchedRules));
        payload.put("file_guard_hits", MatchedRuleProjection.fileGuardHits(fileGuardHits));
        // The decision is on the payload because a per-rule level is not recoverable: agent-core
        // marks only deny in the matched-rule string, so ask and allow read the same. A confirmation
        // is raised on ask and nothing else, which makes this field constant today and honest.
        payload.put("decision", "ask");
        // Graded on everything the decision matched, file-guard hits included: a guarded path is a
        // fact about this very call, exactly like a command rule.
        List<String> graded = new ArrayList<>(matchedRules);
        graded.addAll(fileGuardHits);
        payload.put("risk_hint", riskHints.riskHintFor(toolName, graded));
        // Declared from the same constant the acceptance side validates against, so the set a
        // client is shown can never drift from the set that is actually honoured.
        payload.put("actions", PermissionConfirmResume.ACTIONS);

        // The ASK decision record is emitted here: the observer rail never runs on this branch,
        // because the interrupt ends the callback chain before it is reached.
        emitAskRecord(toolName, toolCallId, matchedRules);
        // Wording is the client's job (the payload carries the facts it needs). This line only has
        // to survive a generic A2A client, which renders the interrupt message as status text, so
        // it names the tool and nothing else -- no rule identifiers, no grade.
        return new AskShape("工具 " + toolName + " 请求确认", payload);
    }

    /**
     * What one ASK produces: the human-readable prompt and the structured payload.
     *
     * @param prompt text for the interrupt request's message
     * @param payload object for {@code context.guardrail_ask}
     * @since 0.1.1
     */
    public record AskShape(String prompt, Map<String, Object> payload) {
    }

    private String resolveToolName(InterruptRequest original, ToolCall toolCall) {
        Object fromContext = original == null ? null
                : original.getExtraFields().get("tool_name");
        if (fromContext != null && !String.valueOf(fromContext).isBlank()) {
            return String.valueOf(fromContext);
        }
        return toolCall == null || toolCall.getName() == null ? "" : toolCall.getName();
    }

    private String recoverMatchedRule(String toolName, Map<String, Object> toolArgs) {
        if (engine == null) {
            return "";
        }
        try {
            PermissionResult result = engine.checkPermission(toolName, toolArgs);
            return result.getMatchedRule() == null ? "" : result.getMatchedRule();
        } catch (RuntimeException e) {
            LOGGER.warn("Failed to recover the matched rule for tool '{}': {}", toolName, e.getMessage());
            return "";
        }
    }

    private static void splitMatchedRule(String matchedRule, List<String> matchedRules, List<String> fileGuardHits) {
        if (matchedRule == null || matchedRule.isBlank()) {
            return;
        }
        for (String segment : matchedRule.split(MATCHED_RULE_SEPARATOR)) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (trimmed.startsWith(FILE_GUARD_PREFIX)) {
                fileGuardHits.add(trimmed);
            } else {
                matchedRules.add(trimmed);
            }
        }
    }

    private static String commandSummary(Map<String, Object> toolArgs) {
        if (toolArgs == null || toolArgs.isEmpty()) {
            return "";
        }
        for (String key : SHELL_ARG_KEYS) {
            Object value = toolArgs.get(key);
            if (value != null && !String.valueOf(value).isBlank()) {
                return String.valueOf(value);
            }
        }
        return toolArgs.toString();
    }

    private void emitAskRecord(String toolName, String toolCallId, List<String> matchedRules) {
        try {
            listener.onDecision(new GuardrailDecisionRecord(GuardrailDecision.ASK, toolName, toolCallId,
                    matchedRules.isEmpty() ? "" : String.join(",", matchedRules), System.currentTimeMillis()));
        } catch (RuntimeException e) {
            LOGGER.warn("Guardrail audit listener failed for an ASK record on tool '{}': {}", toolName,
                    e.getMessage());
        }
    }
}
