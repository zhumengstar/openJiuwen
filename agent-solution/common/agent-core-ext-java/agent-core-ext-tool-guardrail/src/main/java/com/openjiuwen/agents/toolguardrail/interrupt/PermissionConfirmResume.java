/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import com.openjiuwen.harness.security.PermissionConfirmResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Accepts the confirmation a user returned and decides what should happen next.
 *
 * <p>Takes a plain map rather than a request object on purpose: request types belong to the runtime
 * module and this extension must not depend on it. Locating the payload in the inbound message and
 * stripping it from the model input stay with the host.</p>
 *
 * <p>This module does not verify a credential. Replay protection for interrupt resumes is a generic
 * interrupt-layer capability tracked separately, so a repeated confirmation is currently accepted
 * again.</p>
 *
 * <p>Ending the whole task travels the same resume path as a refusal instead of a separate cancel
 * channel. A cancel that never enters the agent would leave agent-core's suspended interrupt behind,
 * and that interrupt would capture the next turn of the same conversation. Resuming lets agent-core
 * clear it and gives the pending call a result; the permission rail then stops the loop before the
 * model runs again (see {@link GuardrailCancelResponse}).</p>
 *
 * @since 0.1.1
 */
public final class PermissionConfirmResume {
    /** Key under which a client returns its confirmation; a cross-module contract. */
    public static final String CONFIRM_KEY = "guardrail_confirm";

    /** Payload field naming the user's choice. */
    public static final String ACTION = "action";

    /** Payload field naming the tool call the confirmation belongs to. */
    public static final String TOOL_CALL_ID = "tool_call_id";

    /** Payload field carrying the rejection reason handed back to the model. */
    public static final String FEEDBACK = "feedback";

    /** The user allows this tool call. */
    public static final String ACTION_ALLOW = "allow";

    /** The user refuses this tool call; the task continues. */
    public static final String ACTION_REJECT = "reject";

    /** The user refuses this tool call and ends the task. */
    public static final String ACTION_CANCEL = "cancel";

    /** Actions a confirmation may carry, announced to the client in the ask payload. */
    public static final List<String> ACTIONS = List.of(ACTION_ALLOW, ACTION_REJECT, ACTION_CANCEL);

    private static final Logger LOGGER = LoggerFactory.getLogger(PermissionConfirmResume.class);

    private PermissionConfirmResume() {
    }

    /**
     * Accepts a confirmation payload and returns what the host should do.
     *
     * <p>Targeting the resume input by tool call id is what keeps several interrupts alive on one
     * task from answering each other.</p>
     *
     * @param confirmPayload the confirmation the client returned, may be null
     * @return the outcome; never null
     * @since 0.1.1
     */
    public static ConfirmOutcome accept(Map<String, Object> confirmPayload) {
        if (confirmPayload == null || confirmPayload.isEmpty()) {
            return new ConfirmOutcome.NotApplicable();
        }
        String action = text(confirmPayload.get(ACTION)).toLowerCase(Locale.ROOT);
        if (!ACTIONS.contains(action)) {
            LOGGER.warn("Ignoring a confirmation with an unknown action '{}'; expected one of {}", action, ACTIONS);
            return new ConfirmOutcome.NotApplicable();
        }
        String toolCallId = text(confirmPayload.get(TOOL_CALL_ID));
        if (toolCallId.isBlank()) {
            LOGGER.warn("Ignoring a confirmation without a tool call id; it cannot be targeted");
            return new ConfirmOutcome.NotApplicable();
        }
        String feedback = text(confirmPayload.get(FEEDBACK));
        Object response = ACTION_CANCEL.equals(action) ? new GuardrailCancelResponse(feedback)
                : new PermissionConfirmResponse(ACTION_ALLOW.equals(action), feedback, false);
        LOGGER.info("Confirmation resumes the tool call toolCallId={} action={}", toolCallId, action);
        return new ConfirmOutcome.Proceed(Map.of(toolCallId, response));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
