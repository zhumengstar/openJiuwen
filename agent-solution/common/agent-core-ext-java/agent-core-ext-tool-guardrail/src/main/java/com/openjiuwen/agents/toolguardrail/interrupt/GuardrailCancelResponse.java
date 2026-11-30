/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.toolguardrail.interrupt;

import com.openjiuwen.harness.security.PermissionConfirmResponse;

import java.io.Serializable;

/**
 * A confirmation that refuses the suspended call and ends the whole task.
 *
 * <p>It is a refusal first, on purpose. Resuming with a refusal is what gets agent-core to clear the
 * suspended interrupt and give the pending tool call a result, and those two are exactly the
 * leftovers that would otherwise capture the user's next question: the interrupt would take the next
 * turn as its resume input, and a tool call without a result is a message sequence model endpoints
 * reject. The permission rail recognizes this type and additionally asks the loop to stop before the
 * model is called again.</p>
 *
 * <p>Carries an ordinary refusal together with task cancellation through the resume boundary.
 * The permission rail unwraps the refusal before delegating to its permission handler.</p>
 *
 * @since 0.1.2
 */
public class GuardrailCancelResponse implements Serializable {
    /** Tool result the model context keeps for the cancelled call when the user gave no reason. */
    public static final String CANCELLED_DEFAULT = "[PERMISSION_CANCELLED] The user cancelled this task.";

    private static final long serialVersionUID = 1L;

    private final PermissionConfirmResponse response;

    /**
     * Creates a cancellation.
     *
     * @param feedback reason the user gave; blank falls back to {@link #CANCELLED_DEFAULT}
     * @since 0.1.2
     */
    public GuardrailCancelResponse(String feedback) {
        response = new PermissionConfirmResponse(false,
                feedback == null || feedback.isBlank() ? CANCELLED_DEFAULT : feedback, false, false);
    }

    /**
     * Provides response through the native Core API.
     *
     * @return the native API result
     */
    public PermissionConfirmResponse response() {
        return response;
    }

    /**
     * Provides isApproved through the native Core API.
     *
     * @return the native API result
     */
    public boolean isApproved() {
        return response.isApproved();
    }

    /**
     * Provides getFeedback through the native Core API.
     *
     * @return the native API result
     */
    public String getFeedback() {
        return response.getFeedback();
    }

    /**
     * Provides isAutoConfirm through the native Core API.
     *
     * @return the native API result
     */
    public boolean isAutoConfirm() {
        return response.isAutoConfirm();
    }

    /**
     * Provides isPersistAllow through the native Core API.
     *
     * @return the native API result
     */
    public boolean isPersistAllow() {
        return response.isPersistAllow();
    }
}
