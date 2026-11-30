/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal.desktop;

/**
 * Failure of a desktop backend operation carrying a structured reason.
 *
 * @since 0.1.3
 */
public class DesktopEnvironmentException extends Exception {
    private static final long serialVersionUID = 1L;

    private final String reason;

    /**
     * Create an exception with a reason and message.
     *
     * @param reason  structured reason from {@code MaterialReasons}
     * @param message human readable message
     */
    public DesktopEnvironmentException(String reason, String message) {
        super(message);
        this.reason = reason;
    }

    /**
     * Create an exception with a reason, message and cause.
     *
     * @param reason  structured reason from {@code MaterialReasons}
     * @param message human readable message
     * @param cause   underlying cause
     */
    public DesktopEnvironmentException(String reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }

    /**
     * Return the structured failure reason.
     *
     * @return reason constant
     */
    public String getReason() {
        return reason;
    }
}
