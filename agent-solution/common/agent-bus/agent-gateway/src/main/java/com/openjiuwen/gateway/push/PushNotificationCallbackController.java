/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.push;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.facade.TraceIds;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.auth.AuthRule;
import com.openjiuwen.gateway.governance.auth.Principal;
import com.openjiuwen.gateway.governance.tenant.TenantResolver;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.routing.AgentCardRoute;
import com.openjiuwen.gateway.routing.RdcRouteClient;
import com.openjiuwen.gateway.routing.RouteResolutionException;
import com.openjiuwen.gateway.routing.Router;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * A2A push-notification callback proxy —
 * {@code POST /a2a/push-notifications/callback/{agentId}}
 * (FEAT-011 L2 §2.10 / §4.8, this version's addition). The RT self-installs
 * the callback address at push time ({public-url}/a2a/push-notifications/
 * callback/{caller agentId}; gateway mode puts the gateway at public-url), so
 * notifications arrive here with the target agentId in the path.
 *
 * <p>Processing chain: G1 authentication (the sender is the target runtime's
 * service credential) → G2 credential-bound tenant (no self-reported header) →
 * route chain (search → weighted select → resolve) → forward the body VERBATIM
 * ({@code params.tenant} is NOT injected — the notification body has no params
 * structure, any injection would be a rewrite) → passthrough of the runtime's
 * HTTP status + body. No G3/G4: the notification body is not an A2A method
 * call (no method/params semantics); notificationId idempotency and binding
 * checks belong to the RT receiver. Stateless — no retry, no queue, no
 * persistence; the forward destination comes only from the route chain, never
 * from anything the callback request self-reports (no SSRF surface).
 *
 * @since 0.2.0
 */
@RestController
public class PushNotificationCallbackController {
    private static final String CALLBACK_PATH = "/a2a/push-notifications/callback/";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AuthRule authRule;
    private final TenantResolver tenantResolver;
    private final GovernanceAuditor auditor;
    private final RdcRouteClient rdcRouteClient;
    private final CallbackRuntimeForwarder forwarder;
    private final int callbackMaxBytes;

    /**
     * Construct.
     *
     * @param authRule        G1 authentication rule
     * @param tenantResolver  G2 tenant resolver
     * @param auditor         governance auditor (callback stages + notificationId)
     * @param rdcRouteClient  registry route client (route chain to the caller runtime)
     * @param forwarder       callback transport (verbatim forward, status passthrough)
     * @param callbackMaxBytes callback body limit
     *                        ({@code gateway.push.callback-max-bytes}, default 1MiB)
     */
    public PushNotificationCallbackController(AuthRule authRule, TenantResolver tenantResolver,
                                              GovernanceAuditor auditor, RdcRouteClient rdcRouteClient,
                                              CallbackRuntimeForwarder forwarder,
                                              @Value("${gateway.push.callback-max-bytes:1048576}")
                                              int callbackMaxBytes) {
        this.authRule = authRule;
        this.tenantResolver = tenantResolver;
        this.auditor = auditor;
        this.rdcRouteClient = rdcRouteClient;
        this.forwarder = forwarder;
        this.callbackMaxBytes = callbackMaxBytes;
    }

    /**
     * Relay a push notification to the caller runtime's callback endpoint.
     *
     * @param agentId        caller agent id from the path segment (notification owner)
     * @param authorization  sender (target runtime) service credential — required
     * @param notificationId notification id header (preferred for audit correlation)
     * @param traceparent    W3C {@code traceparent} header (may be absent)
     * @param body           RT push notification body (forwarded verbatim)
     * @return the caller runtime's HTTP status + body (2xx accepted; 404/409
     *         from the RT idempotency / binding checks pass through)
     */
    @PostMapping("/a2a/push-notifications/callback/{agentId}")
    public ResponseEntity<String> callback(
            @PathVariable("agentId") String agentId,
            @RequestHeader(value = "Authorization", required = false) String authorization,
            @RequestHeader(value = "X-A2A-Notification-Id", required = false) String notificationId,
            @RequestHeader(value = "traceparent", required = false) String traceparent,
            @RequestBody String body) {
        GovernanceContext context = new GovernanceContext();
        context.setEntry(GovernanceContext.EntryKind.CALLBACK);
        context.setAgentId(agentId);
        context.setTraceId(TraceIds.fromTraceparent(traceparent));
        String auditNotificationId = notificationId != null && !notificationId.isBlank()
                ? notificationId
                : extractNotificationId(body).orElse(null);
        auditor.auditCallback(context, auditNotificationId, "RECEIVED", null);
        try {
            authenticateSender(context, authorization);
            checkBodyLimit(body);
            String target = routeToOwner(context.tenantId(), agentId) + CALLBACK_PATH + agentId;
            CallbackRuntimeForwarder.ForwardResult result =
                    forwarder.forward(target, authorization, notificationId, body);
            auditor.auditCallback(context, auditNotificationId, "FORWARDED", null);
            return ResponseEntity.status(result.statusCode())
                    .contentType(MediaType.APPLICATION_JSON).body(result.body());
        } catch (GovernanceException ex) {
            ex.setTraceId(context.traceId());
            String stage = "FORWARD_FAILED".equals(ex.code()) ? "FORWARD_FAILED" : "REJECTED";
            auditor.auditCallback(context, auditNotificationId, stage, ex.code());
            throw ex;
        }
    }

    /**
     * Authenticate the sender (G1: the target runtime's service credential) and
     * resolve the credential-bound tenant (G2 — no self-reported header on this
     * entry; the tenant is used for route selection and audit only).
     *
     * @param context       governance context to populate
     * @param authorization raw {@code Authorization} header
     * @throws GovernanceException 401 AUTH_* / 403 TENANT_UNRESOLVED
     */
    private void authenticateSender(GovernanceContext context, String authorization) {
        Principal principal = authRule.authenticate(authorization);
        String tenantId = tenantResolver.resolve(principal, null);
        context.setPrincipalId(principal.principalId());
        context.setTenantId(tenantId);
    }

    /**
     * Enforce the callback body limit (independent of G3's 64KiB inline cap —
     * the notification body is a Task snapshot and may carry a large
     * history/artifacts payload).
     *
     * @param body notification body
     * @throws GovernanceException 413 PAYLOAD_TOO_LARGE over the limit
     */
    private void checkBodyLimit(String body) {
        if (body != null && body.getBytes(StandardCharsets.UTF_8).length > callbackMaxBytes) {
            throw new GovernanceException(HttpStatus.PAYLOAD_TOO_LARGE, "PAYLOAD_TOO_LARGE",
                    "Push notification body exceeds the callback size limit");
        }
    }

    /**
     * Resolve the caller runtime's endpoint via the route chain (search →
     * weighted select → resolve). The destination is taken only from this
     * chain — never from anything the callback request self-reports.
     *
     * @param tenantId credential-bound tenant (G2)
     * @param agentId  caller agent id (path segment)
     * @return the resolved runtime endpoint (no trailing path)
     * @throws GovernanceException 503 RDC_UNAVAILABLE / ROUTE_NO_CANDIDATES /
     *             ROUTE_RESOLVE_FAILED per the existing routing failure codes
     */
    private String routeToOwner(String tenantId, String agentId) {
        List<AgentCardRoute> candidates;
        try {
            candidates = rdcRouteClient.searchInstancesByAgentId(tenantId, agentId);
        } catch (RouteResolutionException ex) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                    "Callback routing search is temporarily unavailable", ex);
        }
        if (candidates.isEmpty()) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "ROUTE_NO_CANDIDATES",
                    "No routable instance for callback agent " + agentId);
        }
        AgentCardRoute chosen = Router.selectByWeight(candidates);
        try {
            return rdcRouteClient.resolveRouteHandle(chosen.routeHandle(), tenantId).endpointUrl();
        } catch (RouteResolutionException ex) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "ROUTE_RESOLVE_FAILED",
                    "Cannot resolve route handle for callback forwarding", ex);
        }
    }

    /**
     * Extract the notification id from the body for audit correlation only
     * (fallback when the {@code X-A2A-Notification-Id} header is absent); the
     * forwarded body is never rewritten from this read.
     *
     * @param body notification body
     * @return the notification id, or empty when absent / unparseable
     */
    private static Optional<String> extractNotificationId(String body) {
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode direct = root.path("notificationId");
            if (direct.isTextual() && !direct.asText().isBlank()) {
                return Optional.of(direct.asText());
            }
            JsonNode inResult = root.path("result").path("notificationId");
            if (inResult.isTextual() && !inResult.asText().isBlank()) {
                return Optional.of(inResult.asText());
            }
            return Optional.empty();
        } catch (JsonProcessingException ex) {
            // Audit-only correlation: an unparseable body still forwards verbatim.
            return Optional.empty();
        }
    }
}
