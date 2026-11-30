/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.http.HttpStatusCode;

/**
 * Thrown by any ingress-governance step (G1–G5) to short-circuit the pipeline
 * with a stable, client-facing error. Carries the HTTP status and a stable
 * {@code code} (e.g. {@code AUTH_MISSING}); {@code traceId} is attached at
 * response-rendering time (obs / G5), not here, so G1 logic stays trace-agnostic.
 *
 * <p>On this exception the gateway MUST NOT query RDC, call runtime, or open SSE
 * (FEAT-011 L2 §1.2, §3 failure rule).
 *
 * <p>Dual error face (L2 §7.3): on the path entry
 * ({@code POST /a2a/agents/{agentId}}) a governance error renders as the
 * standard JSON-RPC face — HTTP 200 + {@link JsonRpcError} envelope echoing the
 * request id — instead of the legacy non-2xx flat body. {@code rpcId} carries
 * the request id node for that rendering, and {@code standardFace} marks the
 * exception as pre-mapped for it. On the root entry both fields stay unset and
 * the legacy flat face is used.
 *
 * @since 0.1.0
 */
public class GovernanceException extends RuntimeException {
    private final HttpStatusCode httpStatus;
    private final String code;
    private String traceId;
    private JsonNode rpcId;
    private boolean standardFace;

    /**
     * Construct.
     *
     * @param httpStatus HTTP status to return (401/403/400/409 ...)
     * @param code stable error code (AUTH_*, TENANT_*, VALIDATION_*, IDEMPOTENCY_*)
     * @param message human-readable message (safe to show callers)
     */
    public GovernanceException(HttpStatusCode httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    /**
     * Construct with an underlying cause.
     *
     * @param httpStatus HTTP status to return
     * @param code stable error code
     * @param message human-readable message
     * @param cause underlying cause
     */
    public GovernanceException(HttpStatusCode httpStatus, String code, String message, Throwable cause) {
        super(message, cause);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    /**
     * Get HTTP status to return.
     *
     * @return HTTP status to return
     */
    public HttpStatusCode httpStatus() {
        return httpStatus;
    }

    /**
     * Get stable error code.
     *
     * @return stable error code
     */
    public String code() {
        return code;
    }

    /**
     * Get request trace id.
     *
     * @return request trace id (set by the audit wrapper; null until then)
     */
    public String traceId() {
        return traceId;
    }

    /**
     * Attach the request trace id so the error body and audit share it.
     *
     * @param traceId the request trace id
     */
    public void setTraceId(String traceId) {
        this.traceId = traceId;
    }

    /**
     * Get the JSON-RPC request id node for standard-face rendering.
     *
     * @return request id node, or null when not captured
     */
    public JsonNode rpcId() {
        return rpcId;
    }

    /**
     * Attach the JSON-RPC request id node for standard-face rendering.
     *
     * @param rpcId request id node
     */
    public void setRpcId(JsonNode rpcId) {
        this.rpcId = rpcId;
    }

    /**
     * Whether this exception renders as the standard JSON-RPC face
     * (path entry) or the legacy flat face (root entry).
     *
     * @return true when the standard JSON-RPC face applies
     */
    public boolean standardFace() {
        return standardFace;
    }

    /**
     * Mark this exception for standard-face rendering (path entry).
     */
    public void markStandardFace() {
        this.standardFace = true;
    }
}
