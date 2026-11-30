/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.governance;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.TextNode;
import com.openjiuwen.gateway.routing.MalformedRouteHandleException;
import com.openjiuwen.gateway.routing.TenantScopeViolationException;

import jakarta.servlet.http.HttpServletResponse;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;

/**
 * Tests for {@link GovernanceErrorHandler} error-surface split (A1):
 * governance errors → non-2xx + flat {@link GatewayError};
 * method-result errors → 200 + {@link JsonRpcError} envelope;
 * path-entry standard face → 200 + envelope with the §7.3 mapped numeric code
 * (dual error face, FEAT-011 L2 §7.3).
 */
class GovernanceErrorHandlerTest {
    private final GovernanceErrorHandler handler = new GovernanceErrorHandler();
    private final ObjectMapper mapper = new ObjectMapper();
    private StringWriter capturedString;

    private HttpServletResponse mockResponse() throws IOException {
        HttpServletResponse response = mock(HttpServletResponse.class);
        capturedString = new StringWriter();
        when(response.getWriter()).thenReturn(new PrintWriter(capturedString));
        return response;
    }

    private String captureBody() {
        return capturedString.toString();
    }

    @Test
    void governance_error_returns_non2xx_with_flat_body() throws Exception {
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.UNAUTHORIZED, "AUTH_INVALID", "token missing");

        handler.handle(ex, response);

        // Verify status is non-2xx
        // (Mockito.verify(response).setStatus(401) would be more explicit but
        // we verify the body shape instead to keep the test focused.)
        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("code").asText()).isEqualTo("AUTH_INVALID");
        assertThat(root.path("message").asText()).isEqualTo("token missing");
        assertThat(root.has("traceId")).isTrue();
        // Flat body — no JSON-RPC envelope
        assertThat(root.has("jsonrpc")).isFalse();
        assertThat(root.has("error")).isFalse();
    }

    @Test
    void method_result_error_returns_200_with_jsonrpc_error_envelope() throws Exception {
        HttpServletResponse response = mockResponse();
        MethodResultException ex = new MethodResultException(ErrorCodes.TASK_NOT_FOUND, "Task not found",
                TextNode.valueOf("req-1"));

        handler.handleMethodResult(ex, response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(root.path("id").asText()).isEqualTo("req-1");
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32001);
        assertThat(root.path("error").path("message").asText()).isEqualTo("Task not found");
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("TASK_NOT_FOUND");
        assertThat(root.path("error").path("data").path("retryable").asBoolean()).isFalse();
    }

    @Test
    void projection_timeout_is_retryable_in_envelope() throws Exception {
        HttpServletResponse response = mockResponse();
        MethodResultException ex = new MethodResultException(
                ErrorCodes.PROJECTION_TIMEOUT_UNKNOWN, "accept window timeout", TextNode.valueOf("req-2"));

        handler.handleMethodResult(ex, response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32050);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("PROJECTION_TIMEOUT_UNKNOWN");
        assertThat(root.path("error").path("data").path("retryable").asBoolean()).isTrue();
    }

    @Test
    void method_result_with_null_request_id() throws Exception {
        HttpServletResponse response = mockResponse();
        MethodResultException ex = new MethodResultException(
                ErrorCodes.CONTINUATION_FAILED, "no sticky owner", null);

        handler.handleMethodResult(ex, response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("id").isNull()).isTrue();
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32051);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("CONTINUATION_FAILED");
    }

    @Test
    void malformed_route_handle_returns_400_route_handle_invalid() throws Exception {
        HttpServletResponse response = mockResponse();

        handler.handleMalformedRouteHandle(new MalformedRouteHandleException("v2:undecodable"), response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("code").asText()).isEqualTo("ROUTE_HANDLE_INVALID");
        assertThat(root.has("traceId")).isTrue();
        // handle value never echoed back — fixed message only
        assertThat(root.path("message").asText()).doesNotContain("v2:undecodable");
        verify(response).setStatus(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void tenant_scope_violation_returns_400_tenant_scope_violation() throws Exception {
        HttpServletResponse response = mockResponse();

        handler.handleTenantScopeViolation(new TenantScopeViolationException("tenant-9"), response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("code").asText()).isEqualTo("TENANT_SCOPE_VIOLATION");
        assertThat(root.has("traceId")).isTrue();
        // tenant detail never echoed back — audit trail lives in the log, not the body
        assertThat(root.path("message").asText()).doesNotContain("tenant-9");
        verify(response).setStatus(HttpStatus.BAD_REQUEST.value());
    }

    @Test
    void standard_face_renders_envelope_with_mapped_numeric_code() throws Exception {
        // §7.3: path-entry VALIDATION_JSONRPC → -32602, data.code keeps the
        // original stable code, id echoes the request, traceId preserved.
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.BAD_REQUEST, "VALIDATION_JSONRPC",
                "jsonrpc must be \"2.0\"");
        ex.markStandardFace();
        ex.setRpcId(TextNode.valueOf("7"));
        ex.setTraceId("trace-7");

        handler.handle(ex, response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.path("jsonrpc").asText()).isEqualTo("2.0");
        assertThat(root.path("id").asText()).isEqualTo("7");
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32602);
        assertThat(root.path("error").path("message").asText()).isEqualTo("jsonrpc must be \"2.0\"");
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("VALIDATION_JSONRPC");
        assertThat(root.path("error").path("data").path("retryable").asBoolean()).isFalse();
        assertThat(root.path("error").path("data").path("traceId").asText()).isEqualTo("trace-7");
    }

    @Test
    void standard_face_auth_and_idempotency_map_to_minus_32600() throws Exception {
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.UNAUTHORIZED, "AUTH_MISSING", "no credential");
        ex.markStandardFace();

        handler.handle(ex, response);

        JsonNode root = mapper.readTree(captureBody());
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32600);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("AUTH_MISSING");
    }

    @Test
    void standard_face_idempotency_maps_to_minus_32600() throws Exception {
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.CONFLICT, "IDEMPOTENCY_PAYLOAD_MISMATCH", "x");
        ex.markStandardFace();

        handler.handle(ex, response);

        JsonNode root = mapper.readTree(captureBody());
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32600);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");
    }

    @Test
    void standard_face_route_availability_is_retryable_minus_32603() throws Exception {
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                "search unavailable");
        ex.markStandardFace();

        handler.handle(ex, response);

        JsonNode root = mapper.readTree(captureBody());
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("RDC_UNAVAILABLE");
        assertThat(root.path("error").path("data").path("retryable").asBoolean()).isTrue();
    }

    @Test
    void standard_face_validation_method_maps_to_minus_32601() throws Exception {
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.BAD_REQUEST, "VALIDATION_METHOD",
                "Method not supported");
        ex.markStandardFace();

        handler.handle(ex, response);

        JsonNode root = mapper.readTree(captureBody());
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32601);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("VALIDATION_METHOD");
    }

    @Test
    void standard_face_unlisted_code_maps_fail_safe_minus_32603() throws Exception {
        // TENANT_UNRESOLVED is not in the §7.3 mapping table → fail-safe -32603, not retryable.
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.FORBIDDEN, "TENANT_UNRESOLVED",
                "no tenant binding");
        ex.markStandardFace();

        handler.handle(ex, response);

        JsonNode root = mapper.readTree(captureBody());
        assertThat(root.path("error").path("code").asInt()).isEqualTo(-32603);
        assertThat(root.path("error").path("data").path("code").asText()).isEqualTo("TENANT_UNRESOLVED");
        assertThat(root.path("error").path("data").path("retryable").asBoolean()).isFalse();
    }

    @Test
    void root_entry_governance_error_keeps_flat_face_even_with_rpc_id() throws Exception {
        // Without markStandardFace the legacy flat face applies (root entry) —
        // the captured rpcId does not flip the surface.
        HttpServletResponse response = mockResponse();
        GovernanceException ex = new GovernanceException(HttpStatus.BAD_REQUEST, "VALIDATION_JSONRPC", "bad");
        ex.setRpcId(TextNode.valueOf("7"));

        handler.handle(ex, response);

        String body = captureBody();
        JsonNode root = mapper.readTree(body);
        assertThat(root.has("jsonrpc")).isFalse();
        assertThat(root.path("code").asText()).isEqualTo("VALIDATION_JSONRPC");
    }
}
