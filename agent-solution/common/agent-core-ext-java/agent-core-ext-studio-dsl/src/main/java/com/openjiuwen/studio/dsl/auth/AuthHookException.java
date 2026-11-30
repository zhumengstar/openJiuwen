/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

/**
 * Diagnosable IAM/OAUTH hook failure (FEAT-031 §4.5.3 / L2 §4.4.1).
 *
 * <p>Codes: {@code AUTH_HOOK_CONFIG_MISSING}, {@code AUTH_HOOK_FAILED}.
 *
 * @since 0.1.1
 */
public final class AuthHookException extends RuntimeException {
    private final String code;
    private final String componentId;
    private final String role;

    /**
     * Creates a new AuthHookException instance.
     *
     * @param code String value
     * @param role String value
     * @param componentId String value
     * @param message String value
     */
    public AuthHookException(String code, String role, String componentId, String message) {
        this(code, role, componentId, message, null);
    }

    /**
     * Creates a new AuthHookException instance.
     *
     * @param code String value
     * @param role String value
     * @param componentId String value
     * @param message String value
     * @param cause Throwable value
     */
    public AuthHookException(String code, String role, String componentId, String message, Throwable cause) {
        super(format(code, role, componentId, message), cause);
        this.code = code == null || code.isBlank() ? "AUTH_HOOK_FAILED" : code;
        this.role = role == null ? "" : role;
        this.componentId = componentId == null ? "" : componentId;
    }

    /**
     * format.
     *
     * @param code String value
     * @param role String value
     * @param componentId String value
     * @param message String value
     * @return String result
     */
    private static String format(String code, String role, String componentId, String message) {
        return "code="
                + code
                + ", role="
                + role
                + ", componentId="
                + componentId
                + ", reason="
                + message;
    }

    /**
     * code.
     *
     * @return String result
     */
    public String code() {
        return code;
    }

    /**
     * role.
     *
     * @return String result
     */
    public String role() {
        return role;
    }

    /**
     * component id.
     *
     * @return String result
     */
    public String componentId() {
        return componentId;
    }
}
