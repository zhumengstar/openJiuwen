/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import com.openjiuwen.gateway.discovery.AgentCardRewriter;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.routing.AgentCardNotFoundException;
import com.openjiuwen.gateway.routing.RdcRouteClient;
import com.openjiuwen.gateway.routing.RouteResolutionException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/**
 * Agent Card discovery endpoint —
 * {@code GET /a2a/agents/{agentId}/.well-known/agent-card.json}
 * (FEAT-011 L2 §2.9 / §4.1, this version's addition). Standard SDK clients
 * fetch the card here before calling the path entry; the request address a
 * standard client uses is decided solely by the card's AgentInterface, so this
 * rewritten card is the gateway's whole influence on standard clients.
 *
 * <p>Data source is the registry's read-card capability (FEAT-048 v2 D2, zero
 * registry change); {@link AgentCardRewriter} rewrites the JSONRPC interface
 * urls to the gateway path entry. G1 authentication is optional
 * ({@code gateway.discovery.auth-required}, default anonymous read — the card
 * is a published artifact and standard SDK pulls carry no gateway credential).
 * The pull behavior is audited; a missing card and a missing permission are
 * the same-shape 404 with no existence hint.
 *
 * @since 0.2.0
 */
@RestController
public class AgentCardDiscoveryController {
    private final RdcRouteClient rdcRouteClient;
    private final AgentCardRewriter rewriter;
    private final GovernanceAuditor auditor;
    private final AuthRule authRule;
    private final boolean authRequired;

    /**
     * Construct.
     *
     * @param rdcRouteClient registry route client (read-card data source)
     * @param rewriter       card rewrite point (single choke)
     * @param auditor        governance auditor
     * @param authRule       G1 authentication rule (enforced only when authRequired)
     * @param authRequired   {@code gateway.discovery.auth-required} (default false = anonymous)
     */
    public AgentCardDiscoveryController(RdcRouteClient rdcRouteClient, AgentCardRewriter rewriter,
                                        GovernanceAuditor auditor, AuthRule authRule,
                                        @Value("${gateway.discovery.auth-required:false}") boolean authRequired) {
        this.rdcRouteClient = rdcRouteClient;
        this.rewriter = rewriter;
        this.auditor = auditor;
        this.authRule = authRule;
        this.authRequired = authRequired;
    }

    /**
     * Serve the rewritten AgentCard for the agent.
     *
     * @param agentId       target agent id from the path segment
     * @param authorization raw {@code Authorization} header (may be absent; required
     *                      only when {@code gateway.discovery.auth-required=true})
     * @param traceparent   W3C {@code traceparent} header (may be absent)
     * @return 200 with the rewritten card JSON; 404 same-shape miss; 503 on
     *         registry unavailability / missing public base url
     */
    @GetMapping("/a2a/agents/{agentId}/.well-known/agent-card.json")
    public ResponseEntity<String> agentCard(
            @PathVariable("agentId") String agentId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "traceparent", required = false) String traceparent) {
        GovernanceContext context = new GovernanceContext();
        context.setEntry(GovernanceContext.EntryKind.DISCOVERY);
        context.setAgentId(agentId);
        context.setTraceId(TraceIds.fromTraceparent(traceparent));
        try {
            if (authRequired) {
                Principal principal = authRule.authenticate(authorization);
                context.setPrincipalId(principal.principalId());
            }
            String body = rewriter.rewrite(rdcRouteClient.getAgentCard(agentId), agentId);
            auditor.auditDiscovery(context, null);
            return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body);
        } catch (GovernanceException ex) {
            ex.setTraceId(context.traceId());
            auditor.auditDiscovery(context, ex.code());
            throw ex;
        } catch (AgentCardNotFoundException ex) {
            // 404 same-shape: no-permission and not-found are indistinguishable
            // (anti-enumeration, FEAT-016) — no existence hint in the body.
            auditor.auditDiscovery(context, "AGENT_CARD_NOT_FOUND");
            throw new GovernanceException(HttpStatus.NOT_FOUND, "AGENT_CARD_NOT_FOUND",
                    "Agent card is not available");
        } catch (RouteResolutionException ex) {
            auditor.auditDiscovery(context, "RDC_UNAVAILABLE");
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                    "Agent card discovery is temporarily unavailable");
        }
    }
}
