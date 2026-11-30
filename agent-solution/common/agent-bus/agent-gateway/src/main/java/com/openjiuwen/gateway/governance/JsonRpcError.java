/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;

/**
 * JSON-RPC 2.0 error envelope for method-result errors (A1, FEAT-011 L2 §8.5.3).
 *
 * <p>Method-result errors (UNKNOWN / TASK_NOT_FOUND / CONTINUATION_FAILED /
 * STREAM_NOT_AVAILABLE / PAYLOAD_REF_UNAVAILABLE / passthrough runtime errors)
 * surface as HTTP 200 + this envelope, not as non-2xx + flat {@link GatewayError}.
 * The envelope carries:
 * <ul>
 *   <li>{@code error.code} — numeric JSON-RPC code (e.g. -32050)</li>
 *   <li>{@code error.message} — human-readable message</li>
 *   <li>{@code error.data.code} — stable string code (e.g. "PROJECTION_TIMEOUT_UNKNOWN")</li>
 *   <li>{@code error.data.retryable} — whether the client should retry</li>
 *   <li>{@code error.data.traceId} — trace correlation id (omitted when absent)</li>
 * </ul>
 *
 * <p>Runtime passthrough errors are re-wrapped: runtime emits only
 * {@code {code, message}} (no {@code data} field — R12 confirmed); gateway
 * enriches with {@code data.code}/{@code retryable} via
 * {@link ErrorCodes#fromRpcCode(int)}.
 *
 * <p>The top-level {@code id} is the {@link com.fasterxml.jackson.databind.JsonNode}
 * captured from the client request, so string / numeric / {@code null} request
 * ids echo verbatim (M2-1, L2 §7.2 — a String type would re-serialize numeric
 * ids as strings and break client correlation).
 *
 * @param jsonrpc always "2.0"
 * @param id JSON-RPC request id node (matches the client request; may be null if unknown)
 * @param error the error object
 * @since 0.1.0
 */
public record JsonRpcError(String jsonrpc, JsonNode id, Error error) {

    /**
     * Construct a JsonRpcError from an ErrorCodes constant.
     *
     * @param requestId JSON-RPC request id node (may be null)
     * @param ec stable error code constant
     * @param message human-readable message
     * @return a complete JsonRpcError envelope
     */
    public static JsonRpcError of(JsonNode requestId, ErrorCodes ec, String message) {
        return new JsonRpcError("2.0", requestId,
                new Error(ec.numericCode(), message,
                        new ErrorData(ec.stableCode(), ec.retryable(), null)));
    }

    /**
     * Construct the standard JSON-RPC face of a {@link GovernanceException}
     * (path-entry dual error face, L2 §7.3): numeric code and retryable flag
     * from the §7.3 mapping, {@code error.data.code} keeps the ORIGINAL stable
     * code.
     *
     * @param requestId JSON-RPC request id node (may be null)
     * @param face standard-face mapping (numeric JSON-RPC code + retryable flag)
     * @param originalCode original stable code (kept in {@code error.data.code})
     * @param message human-readable message
     * @param traceId trace correlation id (may be null)
     * @return a complete standard-face JsonRpcError envelope
     */
    public static JsonRpcError ofFace(JsonNode requestId, FaceMapping face,
            String originalCode, String message, String traceId) {
        return new JsonRpcError("2.0", requestId,
                new Error(face.numericCode(), message, new ErrorData(originalCode, face.retryable(), traceId)));
    }

    /**
     * The JSON-RPC error object.
     *
     * @param code numeric JSON-RPC error code
     * @param message human-readable message
     * @param data stable-code + retryable metadata (may be null for raw passthrough)
     */
    public record Error(int code, String message, ErrorData data) {
    }

    /**
     * Stable-code metadata placed in {@code error.data}.
     *
     * @param code stable string code (e.g. "PROJECTION_TIMEOUT_UNKNOWN")
     * @param retryable whether the client should retry
     * @param traceId trace correlation id (omitted from the body when null)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record ErrorData(String code, boolean retryable, String traceId) {
    }
}
