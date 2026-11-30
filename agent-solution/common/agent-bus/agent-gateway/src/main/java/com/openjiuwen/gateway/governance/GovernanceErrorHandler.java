/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.routing.MalformedRouteHandleException;
import com.openjiuwen.gateway.routing.TenantScopeViolationException;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.io.IOException;
import java.util.UUID;

/**
 * Maps gateway exceptions to stable HTTP + JSON bodies (FEAT-011 L2 §3 / §8.5.3).
 *
 * <p>Two error surface shapes (A1 unified envelope):
 * <ul>
 *   <li><b>Governance / method-front errors</b> ({@link GovernanceException}):
 *       non-2xx HTTP + flat {@link GatewayError} body (unchanged from 730).</li>
 *   <li><b>Method-result errors</b> ({@link MethodResultException}):
 *       HTTP 200 + {@link JsonRpcError} envelope carrying
 *       {@code error.code} (numeric) + {@code error.data.code} (stable string)
 *       + {@code error.data.retryable}.</li>
 * </ul>
 *
 * <p>Dual error face (FEAT-011 L2 §7.3, decision D3=c): when the governance
 * error originates from the path entry ({@code POST /a2a/agents/{agentId}}),
 * {@link GovernanceException#standardFace()} is set and the error renders as
 * the standard JSON-RPC face — HTTP 200 + {@link JsonRpcError} envelope echoing
 * the request id — with the numeric code mapped from the stable code per the
 * §7.3 table ({@code AUTH_*}/{@code IDEMPOTENCY_*}/handle-scope → -32600,
 * listed {@code VALIDATION_*}/{@code PAYLOAD_TOO_LARGE} → -32602,
 * {@code VALIDATION_METHOD} → -32601, routing-availability → -32603
 * retryable, others → -32603 fail-safe). {@code error.data.code} keeps the
 * original stable code and {@code error.data.traceId} the trace.
 *
 * <p>Both bodies are written directly to the {@link HttpServletResponse} as
 * {@code application/json}, bypassing Spring content negotiation. A streaming
 * client that sends {@code Accept: text/event-stream} would otherwise trigger a
 * {@code 406} (no text/event-stream converter for the error body), masking the
 * real error with a transport failure.
 *
 * @since 0.1.0
 */
@RestControllerAdvice
public class GovernanceErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(GovernanceErrorHandler.class);

    private static final int RPC_INVALID_REQUEST = -32600;

    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Handle a governance / routing failure by writing the stable flat JSON
     * error body directly, regardless of the client's {@code Accept} header.
     * On the path entry (dual error face, §7.3) the body is the standard
     * JSON-RPC envelope with HTTP 200 instead.
     *
     * @param ex the failure
     * @param response servlet response to write into
     * @throws IOException if writing the response fails
     */
    @ExceptionHandler(GovernanceException.class)
    public void handle(GovernanceException ex, HttpServletResponse response) throws IOException {
        String traceId = ex.traceId() != null ? ex.traceId() : UUID.randomUUID().toString();
        if (ex.standardFace()) {
            FaceMapping face = standardFace(ex.code());
            JsonRpcError body = JsonRpcError.ofFace(ex.rpcId(), face,
                    ex.code(), ex.getMessage(), traceId);
            response.setStatus(HttpStatus.OK.value());
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write(mapper.writeValueAsString(body));
            response.getWriter().flush();
            return;
        }
        GatewayError flatBody = new GatewayError(ex.code(), ex.getMessage(), traceId);
        response.setStatus(ex.httpStatus().value());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(mapper.writeValueAsString(flatBody));
        response.getWriter().flush();
    }

    /**
     * Map a stable governance code to its standard-face numeric code and
     * retryable flag (L2 §7.3 mapping table).
     *
     * @param code the original stable code
     * @return the face mapping
     */
    private static FaceMapping standardFace(String code) {
        if (code.startsWith("AUTH_") || code.startsWith("IDEMPOTENCY_")
                || "ROUTE_HANDLE_INVALID".equals(code) || "TENANT_SCOPE_VIOLATION".equals(code)) {
            return new FaceMapping(RPC_INVALID_REQUEST, false);
        }
        if ("VALIDATION_JSONRPC".equals(code) || "VALIDATION_MESSAGE".equals(code)
                || "VALIDATION_AGENT_ID".equals(code) || "PAYLOAD_TOO_LARGE".equals(code)) {
            return new FaceMapping(ErrorCodes.VALIDATION_FAILED.numericCode(), false);
        }
        if ("VALIDATION_METHOD".equals(code)) {
            return new FaceMapping(ErrorCodes.VALIDATION_METHOD.numericCode(), false);
        }
        if ("ROUTE_NO_CANDIDATES".equals(code) || "RDC_UNAVAILABLE".equals(code)
                || "ROUTE_RESOLVE_FAILED".equals(code)) {
            return new FaceMapping(ErrorCodes.INTERNAL_ERROR.numericCode(), true);
        }
        return new FaceMapping(ErrorCodes.INTERNAL_ERROR.numericCode(), false);
    }

    /**
     * Handle a method-result error by writing a JSON-RPC {@code error} envelope
     * with HTTP 200 (A1 — method-result errors surface as 200 + JSON-RPC error,
     * not as non-2xx governance errors).
     *
     * @param ex the method-result error
     * @param response servlet response to write into
     * @throws IOException if writing the response fails
     */
    @ExceptionHandler(MethodResultException.class)
    public void handleMethodResult(MethodResultException ex, HttpServletResponse response) throws IOException {
        JsonRpcError body = JsonRpcError.of(ex.requestId(), ex.errorCode(), ex.getMessage());
        response.setStatus(HttpStatus.OK.value());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
        response.getWriter().flush();
    }

    /**
     * Handle a malformed route handle (v3 decode failure / blank handle, FEAT-048
     * L2 §2.4) with HTTP 400. The handle value is never echoed back — the body
     * carries a fixed message.
     *
     * @param ex the malformed-handle failure
     * @param response servlet response to write into
     * @throws IOException if writing the response fails
     */
    @ExceptionHandler(MalformedRouteHandleException.class)
    public void handleMalformedRouteHandle(MalformedRouteHandleException ex, HttpServletResponse response)
            throws IOException {
        log.warn("Malformed route handle rejected: {}", ex.getMessage());
        writeFlatError(response, HttpStatus.BAD_REQUEST, "ROUTE_HANDLE_INVALID",
                "Route handle is invalid or does not match the requested tenant");
    }

    /**
     * Handle a tenant-scope violation with HTTP 400 and an audit-grade warn log
     * (FEAT-048 L2 §2.4 — reject and audit). The body carries a fixed message;
     * no handle or tenant detail is echoed back.
     *
     * @param ex the tenant-scope violation
     * @param response servlet response to write into
     * @throws IOException if writing the response fails
     */
    @ExceptionHandler(TenantScopeViolationException.class)
    public void handleTenantScopeViolation(TenantScopeViolationException ex, HttpServletResponse response)
            throws IOException {
        log.warn("Tenant scope violation rejected (audit): {}", ex.getMessage());
        writeFlatError(response, HttpStatus.BAD_REQUEST, "TENANT_SCOPE_VIOLATION",
                "Route handle does not belong to the requested tenant");
    }

    private void writeFlatError(HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        GatewayError body = new GatewayError(code, message, UUID.randomUUID().toString());
        response.setStatus(status.value());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(mapper.writeValueAsString(body));
        response.getWriter().flush();
    }
}
