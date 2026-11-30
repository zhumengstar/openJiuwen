/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.rail;

import com.openjiuwen.agents.toolguardrail.ToolGuardrailPriorities;
import com.openjiuwen.agents.toolguardrail.interrupt.GuardrailCancelResponse;
import com.openjiuwen.agents.toolguardrail.interrupt.PermissionAskInterruptMapper;
import com.openjiuwen.core.foundation.llm.schema.ToolCall;
import com.openjiuwen.core.singleagent.rail.AgentCallbackContext;
import com.openjiuwen.core.singleagent.rail.ToolCallInputs;
import com.openjiuwen.harness.rails.interrupt.InterruptDecision;
import com.openjiuwen.harness.rails.interrupt.InterruptResult;
import com.openjiuwen.harness.rails.interrupt.RejectResult;
import com.openjiuwen.harness.rails.security.PermissionInterruptRail;
import com.openjiuwen.harness.security.PermissionConfirmResponse;
import com.openjiuwen.harness.security.PermissionEngine;
import com.openjiuwen.harness.security.ToolPermissionHost;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Completes the confirmation interrupt that agent-core raises for an ASK decision.
 *
 * <p>Every decision still comes from core's engine. This rail takes over only the construction of
 * the interrupt request: core's interrupt context carries just the tool name, while the client
 * needs the command, matched rules and risk hint to decide, and the runtime needs an interrupt kind
 * to dispatch on. Those cannot be injected from outside the rail, because the request is built
 * inside core and thrown immediately.</p>
 *
 * <p>No decision is changed: the allow, deny and resume branches return core's result untouched. A
 * cancellation keeps the parent's refusal as well and only adds a request to stop the loop.</p>
 *
 * @since 0.1.1
 */

public class GuardrailPermissionRail extends PermissionInterruptRail {
    /** agent-core's marker for "this call is not going to execute". */
    private static final String SKIP_TOOL_KEY = "_skip_tool";

    /** Final answer the task ends with when the user cancels at a confirmation. */
    private static final String CANCELLED_OUTPUT = "已取消本次任务。";

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger(GuardrailPermissionRail.class);

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private final PermissionAskInterruptMapper mapper;

    /**
     * Creates the rail.
     *
     * @param engine decision engine
     * @param host tool permission host supplying the snapshot
     * @param mapper interrupt context mapper; null leaves core's request untouched
     * @since 0.1.1
     */
    public GuardrailPermissionRail(PermissionEngine engine, ToolPermissionHost host,
            PermissionAskInterruptMapper mapper) {
        super(engine.getConfig(), engine, List.of(), null, null, host);
        this.mapper = mapper;
        // Same convention as sibling extensions: a rail declares its own priority from the single table.
        setPriority(ToolGuardrailPriorities.PERMISSION_INTERRUPT);
    }

    /**
     * Skips the whole permission evaluation when an earlier rail already blocked this call.
     *
     * <p>agent-core fires every before-tool-call rail regardless of the skip marker; only the tool
     * body checks it. Without this guard a call the allowed-tools gate already rejected would still
     * be evaluated and could raise a confirmation for a tool that is never going to run.</p>
     *
     * @param ctx callback context
     * @since 0.1.1
     */
    @Override
    public void beforeToolCall(AgentCallbackContext ctx) {
        if (isAlreadyBlocked(ctx)) {
            return;
        }
        super.beforeToolCall(ctx);
    }

    /**
     * Stops the loop after a cancellation, before the model is called again.
     *
     * <p>Only the stop is added here; the refusal itself is the parent's, so the cancelled call gets
     * the same kind of tool result a refusal would. By the time this runs agent-core has already
     * cleared the suspended interrupt on its way into the replay, and the refusal gives the pending
     * call its result, so nothing is left for the next turn to trip over. The request is honored at
     * the loop's next model call, which agent-core skips when a stop is pending.</p>
     *
     * @param ctx callback context
     * @param toolCall the cancelled call
     * @since 0.1.2
     */
    private static void requestStop(AgentCallbackContext ctx, ToolCall toolCall) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("output", CANCELLED_OUTPUT);
        result.put("result_type", "answer");
        result.put("cancelled", Boolean.TRUE);
        ctx.requestForceFinish(result);
        LOGGER.info("Guardrail confirmation cancelled the task at toolCallId={}",
                toolCall == null ? "" : toolCall.getId());
    }

    /**
     * Reads the arguments the permission engine was given.
     *
     * <p>Mirrors agent-core's own extraction, which reads the callback inputs and never the tool
     * call's raw argument string. Reading a different source here would let the confirmation quote
     * rules from a different invocation than the one that was actually judged — business rails may
     * rewrite the inputs before the guardrail sees them.</p>
     *
     * @param ctx callback context
     * @return the argument map, empty when absent
     * @since 0.1.1
     */
    private static Map<String, Object> toolArgsOf(AgentCallbackContext ctx) {
        Object raw = ctx.getInputs() instanceof ToolCallInputs inputs ? inputs.getToolArgs() : null;
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> args = new LinkedHashMap<>();
            map.forEach((key, value) -> args.put(String.valueOf(key), value));
            return args;
        }
        if (raw instanceof String text && !text.isBlank()) {
            try {
                return JSON.readValue(text, new TypeReference<Map<String, Object>>() { });
            } catch (JsonProcessingException e) {
                LOGGER.debug("Tool arguments are not a JSON object: {}", e.getMessage());
            }
        }
        return Map.of();
    }

    /**
     * Reports whether an earlier rail has already blocked this tool call.
     *
     * @param ctx callback context
     * @return true when the skip marker is set
     * @since 0.1.1
     */
    static boolean isAlreadyBlocked(AgentCallbackContext ctx) {
        return ctx.getExtra() != null && Boolean.TRUE.equals(ctx.getExtra().get(SKIP_TOOL_KEY));
    }

    /**
     * Applies only a resume input that is genuinely a permission confirmation.
     *
     * <p>agent-core routes a resume by tool call id and does not check the interrupt kind, while its
     * confirmation parser accepts any map. A payload delivered for a different kind of interrupt on
     * the same tool call — a delegate's remote result, say — would therefore be read as "approval
     * field missing" and turn a successful call into a refusal.</p>
     *
     * <p>Anything that is not a confirmation is handed to the parent as no input at all, so the call
     * is evaluated afresh. Asking once more is the safe outcome; reading foreign data as an approval
     * or a refusal is not.</p>
     *
     * @param ctx callback context
     * @param toolCall the tool call being resumed
     * @param userInput the resume input agent-core matched to this tool call
     * @return the parent's decision, enriched when it is a confirmation interrupt
     * @since 0.1.1
     */
    @Override
    protected InterruptDecision resolveInterrupt(AgentCallbackContext ctx, ToolCall toolCall, Object userInput) {
        Object confirmation;
        if (userInput instanceof GuardrailCancelResponse cancelled) {
            confirmation = cancelled.response();
        } else if (userInput != null && !(userInput instanceof PermissionConfirmResponse)) {
            LOGGER.info("Ignoring a resume input of type {} on a permission interrupt; re-evaluating the call",
                    userInput.getClass().getName());
            confirmation = null;
        } else {
            confirmation = userInput;
        }
        InterruptDecision decision = super.resolveInterrupt(ctx, toolCall, confirmation);
        if (userInput instanceof GuardrailCancelResponse && decision instanceof RejectResult) {
            requestStop(ctx, toolCall);
            return decision;
        }
        if (mapper == null || !(decision instanceof InterruptResult interruptResult)) {
            return decision;
        }
        return interrupt(mapper.enrich(interruptResult.request(), toolCall, toolArgsOf(ctx)));
    }
}
