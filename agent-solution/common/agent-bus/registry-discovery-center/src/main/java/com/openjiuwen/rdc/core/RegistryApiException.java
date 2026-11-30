/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Unified API error surface (FEAT-048 L2 §2.5): every domain failure carries
 * one of the fixed error codes; {@code ApiErrorMapper} maps the code to the
 * HTTP status and the {@code {"code","message","traceId"}} body.
 *
 * @since 0.1.0 (2026)
 */
public class RegistryApiException extends RuntimeException {
    private final Code code;

    /**
     * Builds the exception with its unified error code.
     *
     * @param code the unified error code
     * @param message the human-readable failure detail
     */
    public RegistryApiException(Code code, String message) {
        super(message);
        this.code = code;
    }

    /**
     * Builds the exception with its unified error code and cause.
     *
     * @param code the unified error code
     * @param message the human-readable failure detail
     * @param cause the underlying failure
     */
    public RegistryApiException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }

    /**
     * Fixed unified error codes; the HTTP status mapping lives in the API
     * layer ({@code ApiErrorMapper}) so the core stays HTTP-free.
     */
    public enum Code {
        /**
         * 400 — invalid parameters (agentId naming, card name mismatch, missing body fields).
         */
        INVALID_ARGUMENT,

        /**
         * 400 — reserved capability slot invoked (S1 watch placeholder).
         */
        CAPABILITY_NOT_SUPPORTED,

        /**
         * 401 — token missing or invalid (authentication adapter verdict).
         */
        UNAUTHENTICATED,

        /**
         * 403 — caller tenant does not match the resource/handle tenant (rejected and audited).
         */
        TENANT_MISMATCH,

        /**
         * 404 — the agent card does not exist (D1/D2; distinct from the empty-candidate state).
         */
        AGENT_NOT_FOUND,

        /**
         * 404 — the instance does not exist (heartbeat on a removed instance / D4 past grace).
         */
        INSTANCE_NOT_FOUND,

        /**
         * 410 — the requested registration path is disabled by RegistrationPathGuard.
         */
        REGISTRATION_DISABLED,

        /**
         * 429 — per-tenant rate limit exceeded.
         */
        RATE_LIMITED,

        /**
         * 503 — backend store unavailable (self database / nacos connection).
         */
        BACKEND_UNAVAILABLE,

        /**
         * 500 — unexpected failure; traceId correlates the logs.
         */
        INTERNAL
    }

    /**
     * Returns the unified error code carried by this failure.
     *
     * @return the error code, never null
     */
    public Code code() {
        return code;
    }

    /**
     * Factory for 400 INVALID_ARGUMENT validation failures.
     *
     * @param message the validation failure detail
     * @return the mapped exception
     */
    public static RegistryApiException invalidArgument(String message) {
        return new RegistryApiException(Code.INVALID_ARGUMENT, message);
    }

    /**
     * Factory for 404 AGENT_NOT_FOUND.
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException agentNotFound(String message) {
        return new RegistryApiException(Code.AGENT_NOT_FOUND, message);
    }

    /**
     * Factory for 404 INSTANCE_NOT_FOUND.
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException instanceNotFound(String message) {
        return new RegistryApiException(Code.INSTANCE_NOT_FOUND, message);
    }

    /**
     * Factory for 410 REGISTRATION_DISABLED.
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException registrationDisabled(String message) {
        return new RegistryApiException(Code.REGISTRATION_DISABLED, message);
    }

    /**
     * Factory for 403 TENANT_MISMATCH (rejected and audited by the caller).
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException tenantMismatch(String message) {
        return new RegistryApiException(Code.TENANT_MISMATCH, message);
    }

    /**
     * Factory for 503 BACKEND_UNAVAILABLE.
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException backendUnavailable(String message) {
        return new RegistryApiException(Code.BACKEND_UNAVAILABLE, message);
    }

    /**
     * Factory for 400 INVALID_ARGUMENT on reserved capability slots (S1).
     *
     * @param message the failure detail naming the disabled capability
     * @return the mapped exception
     */
    public static RegistryApiException capabilityNotSupported(String message) {
        return new RegistryApiException(Code.CAPABILITY_NOT_SUPPORTED, message);
    }

    /**
     * Factory for 429 RATE_LIMITED.
     *
     * @param message the failure detail
     * @return the mapped exception
     */
    public static RegistryApiException rateLimited(String message) {
        return new RegistryApiException(Code.RATE_LIMITED, message);
    }
}
