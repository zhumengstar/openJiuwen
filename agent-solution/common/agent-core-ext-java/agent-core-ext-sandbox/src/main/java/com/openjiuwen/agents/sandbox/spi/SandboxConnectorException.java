/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.sandbox.spi;

/**
 * Failure raised by a connector. Command exit codes are never reported through this exception.
 *
 * @since 0.1.3
 */
public class SandboxConnectorException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    private final Kind kind;

    /**
     * Creates the exception.
     *
     * @param kind failure kind
     * @param message human readable reason
     */
    public SandboxConnectorException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    /**
     * Creates the exception with its cause.
     *
     * @param kind failure kind
     * @param message human readable reason
     * @param cause original failure
     */
    public SandboxConnectorException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    /**
     * Returns the failure kind.
     *
     * @return failure kind
     */
    public Kind getKind() {
        return kind;
    }

    /**
     * Failure kinds shared by all connectors.
     *
     * @since 0.1.3
     */
    public enum Kind {
        /** Invalid argument or a 400 response; not retried. */
        BAD_REQUEST,

        /** Authentication or authorization failed after one endpoint refresh. */
        UNAUTHORIZED,

        /** The sandbox does not exist or is not running; never recreated. */
        SANDBOX_NOT_RUNNING,

        /** Command or transport timeout; not retried. */
        TIMEOUT,

        /** Network failure or 5xx; idempotent reads are retried with backoff. */
        UNAVAILABLE,

        /** Capability not declared and the shell fallback cannot emulate it. */
        UNSUPPORTED
    }
}
