/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.GovernancePipeline;

import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.io.IOException;

/**
 * A2A JSON-RPC facade entry — {@code POST /a2a} (FEAT-011 L2 §1.1 / §4.9 GW-1).
 *
 * <p>The entry is a thin shell: it builds the governance context (root entry,
 * no path agentId), resolves the trace id, and delegates to the shared
 * {@link GovernancePipeline} (G1→G3 + rejection audit) and {@link A2aDispatcher}
 * (G4 + method fan-out) — the same sequence the path entry
 * {@code AgentPathA2aController} runs, so governance cannot drift between the
 * two faces. Governance errors are decorated at the catch point (trace id; the
 * root keeps the legacy flat face) and rendered by the advice.
 *
 * @since 0.1.0
 */
@RestController
public class A2aController {
    private final GovernancePipeline pipeline;
    private final A2aDispatcher dispatcher;

    /**
     * Construct.
     *
     * @param pipeline  shared G1→G3 governance orchestration
     * @param dispatcher shared G4 + dispatch family (root and path entries)
     */
    public A2aController(GovernancePipeline pipeline, A2aDispatcher dispatcher) {
        this.pipeline = pipeline;
        this.dispatcher = dispatcher;
    }

    /**
     * Receive an A2A JSON-RPC request on the root entry.
     *
     * @param authorization     raw {@code Authorization} header (may be absent)
     * @param traceparent       W3C {@code traceparent} header (may be absent)
     * @param selfReportedTenant raw {@code X-Tenant-Id} header (may be absent; discarded by G2)
     * @param jsonRpcBody       raw JSON-RPC envelope (parsed by G3)
     * @param response          servlet response (used to write the SSE stream)
     * @return sync response body, or {@code null} once an SSE stream has been written
     * @throws IOException if writing the SSE stream to the client fails (disconnect)
     */
    @PostMapping("/a2a")
    public Object postA2a(
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestHeader(value = "X-Tenant-Id", required = false) String selfReportedTenant,
            @RequestBody String jsonRpcBody,
            HttpServletResponse response) throws IOException {
        GovernanceContext context = pipeline.newContext(jsonRpcBody, GovernanceContext.EntryKind.ROOT, null);
        context.setTraceId(TraceIds.fromTraceparent(traceparent));
        try {
            pipeline.run(context, authorization, selfReportedTenant);
            return dispatcher.dispatch(context, response).orElse(null);
        } catch (GovernanceException ex) {
            throw pipeline.decorate(context, ex);
        }
    }
}
