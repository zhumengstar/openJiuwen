/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.GovernancePipeline;
import com.openjiuwen.gateway.routing.MalformedRouteHandleException;
import com.openjiuwen.gateway.routing.TenantScopeViolationException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * Path-entry A2A JSON-RPC facade — {@code POST /a2a/agents/{agentId}}
 * (FEAT-011 L2 §3.8 / §4.1, this version's addition). Serves standard SDK
 * clients, the declared-profile RT callers and hosted registration-card
 * consumers: the agentId comes from the path segment (code-guaranteed
 * addressing, unlike the root entry's {@code metadata.agentId} convention).
 *
 * <p>Dispatch is fully symmetric with the root entry — same
 * {@link GovernancePipeline} sequence (with the path agentId pre-injected
 * before G1) and the same {@link A2aDispatcher} family. The error face is the
 * standard JSON-RPC envelope (dual error face, L2 §7.3 D3=c): governance /
 * front errors render as HTTP 200 + {@code JsonRpcError} with the request id
 * echoed, mapped per the §7.3 table — the decorate at the catch point marks
 * the standard face because the context entry is PATH. The FEAT-048 handle /
 * tenant-scope SPI failures (not {@code GovernanceException} channel) are
 * converted here with their fixed messages so they land on the same face.
 *
 * @since 0.2.0
 */
@RestController
public class AgentPathA2aController {
    private static final String HANDLE_MESSAGE =
            "Route handle is invalid or does not match the requested tenant";
    private static final String SCOPE_MESSAGE =
            "Route handle does not belong to the requested tenant";

    private final GovernancePipeline pipeline;
    private final A2aDispatcher dispatcher;

    /**
     * Construct.
     *
     * @param pipeline  shared G1→G3 governance orchestration
     * @param dispatcher shared G4 + dispatch family (root and path entries)
     */
    public AgentPathA2aController(GovernancePipeline pipeline, A2aDispatcher dispatcher) {
        this.pipeline = pipeline;
        this.dispatcher = dispatcher;
    }

    /**
     * Receive an A2A JSON-RPC request addressed by the path agentId.
     *
     * @param agentId    target agent id from the path segment (code-guaranteed)
     * @param request    servlet request; supplies the {@code Authorization},
     *                   {@code traceparent} and {@code X-Tenant-Id} headers (all may be absent)
     * @param jsonRpcBody raw JSON-RPC envelope (parsed by G3)
     * @param response   servlet response (used to write the SSE stream)
     * @return sync response body, or {@code null} once an SSE stream has been written
     * @throws IOException if writing the SSE stream to the client fails (disconnect)
     */
    @PostMapping("/a2a/agents/{agentId}")
    public Object postAgentA2a(
            @PathVariable("agentId") String agentId,
            HttpServletRequest request,
            @RequestBody String jsonRpcBody,
            HttpServletResponse response) throws IOException {
        String authorization = request.getHeader("Authorization");
        String traceparent = request.getHeader("traceparent");
        String selfReportedTenant = request.getHeader("X-Tenant-Id");
        GovernanceContext context = pipeline.newContext(jsonRpcBody, GovernanceContext.EntryKind.PATH, agentId);
        context.setTraceId(TraceIds.fromTraceparent(traceparent));
        try {
            pipeline.run(context, authorization, selfReportedTenant);
            return dispatcher.dispatch(context, response).orElse(null);
        } catch (GovernanceException ex) {
            throw pipeline.decorate(context, ex);
        } catch (MalformedRouteHandleException ex) {
            throw pipeline.asGovernance(context, "ROUTE_HANDLE_INVALID", HANDLE_MESSAGE);
        } catch (TenantScopeViolationException ex) {
            throw pipeline.asGovernance(context, "TENANT_SCOPE_VIOLATION", SCOPE_MESSAGE);
        }
    }
}
