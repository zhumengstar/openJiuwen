/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.controller.common;

/**
 * Business exception carrying a {@link ControllerReasonCode} — the Java stand-in for the
 * Python {@code JiuWenBaseException} on controller paths: {@code ControllerMode#stream}
 * transparently surfaces {@link #getCode()} as the ERROR frame's {@code data.code}
 * (oracle {@code control_mode.py:165-172}).
 *
 * @since 0.1.1
 */
public class ControllerExecutionException extends RuntimeException {
    private final ControllerReasonCode reasonCode;

    /**
     * Exception with reason code and formatted message.
     *
     * @param reasonCode reason code
     * @param message formatted message
     * @since 0.1.1
     */
    public ControllerExecutionException(ControllerReasonCode reasonCode, String message) {
        super(message);
        this.reasonCode = reasonCode;
    }

    /**
     * Exception with reason code, message and cause.
     *
     * @param reasonCode reason code
     * @param message formatted message
     * @param cause cause
     * @since 0.1.1
     */
    public ControllerExecutionException(ControllerReasonCode reasonCode, String message, Throwable cause) {
        super(message, cause);
        this.reasonCode = reasonCode;
    }

    /**
     * reasonCode.
     *
     * @return reason code (never null)
     * @since 0.1.1
     */
    public ControllerReasonCode getReasonCode() {
        return reasonCode;
    }

    /**
     * Numeric error code for the ERROR frame payload.
     *
     * @return code
     * @since 0.1.1
     */
    public int getCode() {
        return reasonCode.getCode();
    }
}
