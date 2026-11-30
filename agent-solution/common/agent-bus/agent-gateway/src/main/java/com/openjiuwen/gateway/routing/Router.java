/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.gateway.direct.AgentRuntimeClient;
import com.openjiuwen.gateway.governance.ErrorCodes;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.MethodResultException;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

/**
 * Routes a create call over the direct path (FEAT-011 L2 §4): resolve the
 * effective agent (explicit; C2 removed the default-Agent fallback, so a
 * create-type request always carries an agentId validated in G3) → search the
 * registry → weighted-select a candidate → resolve the route handle → forward
 * synchronously → on first taskId, bind the owner index. Failures (no
 * candidate / resolve failure) surface as
 * governance-layer errors that the S5 path returns — never a fabricated success.
 *
 * <p>Owner-hit read paths (routeGet / routeResume / routeSubscribe /
 * routeResumeStream, L2 §4.3 M1-1/M1-2) look the owner up in the
 * {@link OwnerIndex}, renew the binding via {@code touch} after a successful
 * resolve (§8 #4), and forward. A miss with target info
 * ({@code ctx.agentId()}) runs the verify chain (search → select → resolve →
 * forward the original body by method; the runtime snapshot / -32001 is passed
 * through per the verify result, and the verify result is NOT written back to
 * the owner index — ownership stays unconfirmed outside the create path). A
 * miss without target info, or a verify-chain transport failure, surfaces as
 * {@code ROUTE_OWNERSHIP_UNKNOWN}(-32055).
 *
 * @since 0.1.0
 */
@Component
public class Router {
    private final RdcRouteClient rdc;
    private final AgentRuntimeClient runtime;
    private final OwnerIndex ownerIndex;
    private final ObjectMapper mapper = new ObjectMapper();

    /**
     * Construct.
     *
     * @param rdc registry route client
     * @param runtime runtime forwarder
     * @param ownerIndex (tenantId, taskId) -> owner binding index
     */
    public Router(RdcRouteClient rdc, AgentRuntimeClient runtime, OwnerIndex ownerIndex) {
        this.rdc = rdc;
        this.runtime = runtime;
        this.ownerIndex = ownerIndex;
    }

    /**
     * Route a create request synchronously and return the runtime's JSON-RPC body.
     *
     * @param ctx governance context (tenantId, agentId, rawBody)
     * @return the runtime response body (forwarded without adding routeHandle/endpoint;
     *         the runtime (FEAT-001) is responsible for not returning physical topology)
     */
    public String routeCreate(GovernanceContext ctx) {
        String effectiveAgentId = ctx.agentId();  // C2: validator guarantees non-null for create-type
        List<AgentCardRoute> candidates;
        try {
            candidates = rdc.searchInstancesByAgentId(ctx.tenantId(), effectiveAgentId);
        } catch (RouteResolutionException ex) {
            // L2-014: registry search-stage failure (network down / empty cache) is distinct from
            // "no candidates" (empty business list). Retryable: transient registry unavailability.
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                    "RDC search unavailable for agent " + effectiveAgentId, ex);
        }
        if (candidates.isEmpty()) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "ROUTE_NO_CANDIDATES",
                    "No routable instance for agent " + effectiveAgentId);
        }
        AgentCardRoute chosen = selectByWeight(candidates);
        ResolvedRoute resolved = resolveOr503(chosen.routeHandle(), ctx.tenantId());
        String response = runtime.invokeSync(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
        extractTaskId(response).filter(s -> !s.isBlank()).ifPresent(
                taskId -> ownerIndex.put(ctx.tenantId(), taskId, chosen.routeHandle(), chosen.targetServiceId()));
        return response;
    }

    /**
     * Route a streaming create and return the runtime's frame stream (L2 §4 P3b).
     * Routing (search/resolve/inject) happens synchronously here so failures
     * surface as clean errors; frame consumption is lazy. The first frame carrying
     * a taskId binds the owner index. Closing the returned stream releases the
     * downstream connection.
     *
     * @param ctx governance context (tenantId, agentId, rawBody)
     * @return lazy stream of SSE data payloads (owner-write hooked)
     */
    public Stream<String> routeStream(GovernanceContext ctx) {
        String effectiveAgentId = ctx.agentId();  // C2: validator guarantees non-null for create-type
        List<AgentCardRoute> candidates;
        try {
            candidates = rdc.searchInstancesByAgentId(ctx.tenantId(), effectiveAgentId);
        } catch (RouteResolutionException ex) {
            // L2-014: registry search-stage failure (network down / empty cache) is distinct from
            // "no candidates" (empty business list). Retryable: transient registry unavailability.
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                    "RDC search unavailable for agent " + effectiveAgentId, ex);
        }
        if (candidates.isEmpty()) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "ROUTE_NO_CANDIDATES",
                    "No routable instance for agent " + effectiveAgentId);
        }
        AgentCardRoute chosen = selectByWeight(candidates);
        ResolvedRoute resolved = resolveOr503(chosen.routeHandle(), ctx.tenantId());
        Stream<String> frames = runtime.openStream(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
        AtomicBoolean ownerWritten = new AtomicBoolean();
        return frames.peek(frame -> {
            if (!ownerWritten.get()) {
                extractTaskId(frame)
                        .filter(s -> !s.isBlank())
                        .ifPresent(taskId -> {
                            if (ownerWritten.compareAndSet(false, true)) {
                                ownerIndex.put(ctx.tenantId(), taskId, chosen.routeHandle(),
                                        chosen.targetServiceId());
                            }
                        });
            }
        });
    }

    /**
     * Route a streaming resume to its original Task owner via the owner index.
     * Read-only re-selection-free forwarding; an owner hit renews the binding
     * after resolve (§8 #4). A miss runs the M1-2 verify chain.
     *
     * <p>与 {@link #routeStream}（流式创建）同构，但路由依据是 owner index 中已有的
     * taskId → routeHandle 绑定（创建时写入），不做 agent 搜索。用于首轮 STREAMING
     * 的续跑场景（FEAT-006 §47：续轮继承首轮 mode，STREAMING 续跑走 SendStreamingMessage）。
     *
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return lazy stream of SSE data payloads
     */
    public Stream<String> routeResumeStream(GovernanceContext ctx) {
        return ownerIndex.find(ctx.tenantId(), ctx.taskId())
                .map(binding -> hitStream(binding, ctx))
                .orElseGet(() -> verifyStream(ctx));
    }

    /**
     * Route a resume to its original Task owner via the owner index (L2 §5).
     * Read-only re-selection-free forwarding; an owner hit renews the binding
     * after resolve (§8 #4). A miss runs the M1-2 verify chain. Runtime
     * association errors (-32001/-32004) are passed through in the body.
     *
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return the runtime response body (passed through as-is)
     */
    public String routeResume(GovernanceContext ctx) {
        return ownerIndex.find(ctx.tenantId(), ctx.taskId())
                .map(binding -> hitSync(binding, ctx))
                .orElseGet(() -> verifySync(ctx));
    }

    /**
     * Route a GetTask query to its Task owner via the owner index (v0830 S6,
     * FEAT-011 L2 §8.1). Read-only: no Task creation, no Agent execution; the
     * original request body (with the caller's JSON-RPC id, M2-1) is forwarded
     * verbatim. An owner hit renews the binding after
     * resolve (§8 #4); a miss runs the M1-2 verify chain. Runtime -32001
     * (task not found) is passed through in the body.
     *
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return the runtime response body (Task snapshot or JSON-RPC error -32001)
     */
    public String routeGet(GovernanceContext ctx) {
        return ownerIndex.find(ctx.tenantId(), ctx.taskId())
                .map(binding -> hitSync(binding, ctx))
                .orElseGet(() -> verifySync(ctx));
    }

    /**
     * Route a SubscribeToTask re-subscription to the Task owner via the owner
     * index (v0830 S8 direct, FEAT-011 L2 §8.3). Opens SSE to runtime's
     * standard SubscribeToTask entry (no streamRef for direct path). An owner
     * hit renews the binding after resolve (§8 #4); a miss runs the M1-2
     * verify chain.
     *
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return lazy stream of SSE data payloads (runtime SubscribeToTask SSE)
     */
    public Stream<String> routeSubscribe(GovernanceContext ctx) {
        return ownerIndex.find(ctx.tenantId(), ctx.taskId())
                .map(binding -> hitStream(binding, ctx))
                .orElseGet(() -> verifyStream(ctx));
    }

    /**
     * Owner-hit synchronous forward: resolve the bound handle, renew the
     * binding (touch, §8 #4), and forward the original body verbatim. Resolve
     * failure stays the A-class 503
     * {@code ROUTE_RESOLVE_FAILED} (§3.3) — a hit means ownership is known.
     *
     * @param binding the owner binding from the index
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return the runtime response body
     */
    private String hitSync(OwnerIndex.OwnerBinding binding, GovernanceContext ctx) {
        ResolvedRoute resolved = resolveOr503(binding.routeHandle(), ctx.tenantId());
        ownerIndex.touch(ctx.tenantId(), ctx.taskId());
        return runtime.invokeSync(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
    }

    /**
     * Owner-hit streaming forward (see {@link #hitSync} for the semantics).
     *
     * @param binding the owner binding from the index
     * @param ctx governance context (tenantId, taskId, rawBody)
     * @return lazy stream of SSE data payloads
     */
    private Stream<String> hitStream(OwnerIndex.OwnerBinding binding, GovernanceContext ctx) {
        ResolvedRoute resolved = resolveOr503(binding.routeHandle(), ctx.tenantId());
        ownerIndex.touch(ctx.tenantId(), ctx.taskId());
        return runtime.openStream(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
    }

    /**
     * M1-2 verify-chain routing stage (L2 §4.3): with target info, re-run
     * search → weighted select → resolve to obtain a routable address. A
     * search/resolve availability failure or an empty candidate set (incl.
     * cross-tenant invisibility — no runtime call, no existence leak, §5.4)
     * means ownership cannot be established → {@code ROUTE_OWNERSHIP_UNKNOWN}.
     * Definite handle violations ({@code MalformedRouteHandleException} /
     * {@code TenantScopeViolationException}) are NOT swallowed — they propagate
     * to the global 400 projection.
     *
     * @param ctx governance context (agentId = target info, tenantId, taskId)
     * @return the resolved route for the forwarded verify call
     */
    private ResolvedRoute verifyRoute(GovernanceContext ctx) {
        if (ctx.agentId() == null || ctx.agentId().isBlank()) {
            throw ownershipUnknown(ctx);
        }
        List<AgentCardRoute> candidates;
        try {
            candidates = rdc.searchInstancesByAgentId(ctx.tenantId(), ctx.agentId());
        } catch (RouteResolutionException ex) {
            throw ownershipUnknown(ctx);
        }
        if (candidates.isEmpty()) {
            throw ownershipUnknown(ctx);
        }
        AgentCardRoute chosen = selectByWeight(candidates);
        try {
            return rdc.resolveRouteHandle(chosen.routeHandle(), ctx.tenantId());
        } catch (RouteResolutionException ex) {
            throw ownershipUnknown(ctx);
        }
    }

    /**
     * Verify-chain synchronous forward: forward the ORIGINAL request body
     * verbatim to the verified address. The runtime snapshot / -32001
     * response is passed through per the verify result; the result is NOT
     * written to the owner index (ownership stays unconfirmed, L2 §4.3).
     *
     * @param ctx governance context (tenantId, taskId, agentId, rawBody)
     * @return the runtime response body
     */
    private String verifySync(GovernanceContext ctx) {
        ResolvedRoute resolved = verifyRoute(ctx);
        try {
            return runtime.invokeSync(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
        } catch (GovernanceException ex) {
            throw verifyTransportFailure(ctx, ex);
        }
    }

    /**
     * Verify-chain streaming forward (see {@link #verifySync} for the semantics).
     *
     * @param ctx governance context (tenantId, taskId, agentId, rawBody)
     * @return lazy stream of SSE data payloads
     */
    private Stream<String> verifyStream(GovernanceContext ctx) {
        ResolvedRoute resolved = verifyRoute(ctx);
        try {
            return runtime.openStream(resolved.endpointUrl(), resolved.routeKey(), ctx.rawBody());
        } catch (GovernanceException ex) {
            throw verifyTransportFailure(ctx, ex);
        }
    }

    /**
     * Project a verify-chain transport failure: a verbatim runtime rejection
     * ({@code RUNTIME_JSONRPC_ERROR}, 200 + JSON-RPC error such as a terminal
     * -32004) IS the verify result and propagates for passthrough; any other
     * transport failure means ownership cannot be established →
     * {@code ROUTE_OWNERSHIP_UNKNOWN} (never a fabricated snapshot, L2 §4.3).
     *
     * @param ctx governance context (requestId echoed on the unknown face)
     * @param ex the transport failure
     * @return the exception to throw
     */
    private static MethodResultException verifyTransportFailure(GovernanceContext ctx, GovernanceException ex) {
        if ("RUNTIME_JSONRPC_ERROR".equals(ex.code())) {
            throw ex;
        }
        return ownershipUnknown(ctx);
    }

    private static MethodResultException ownershipUnknown(GovernanceContext ctx) {
        return new MethodResultException(ErrorCodes.ROUTE_OWNERSHIP_UNKNOWN,
                "cannot establish the owner of task " + ctx.taskId(), ctx.requestId());
    }

    /**
     * Resolve a route handle, mapping an availability failure to the A-class
     * 503 {@code ROUTE_RESOLVE_FAILED}. Definite handle violations propagate.
     *
     * @param routeHandle the bound handle to resolve
     * @param tenantId authoritative caller tenant
     * @return the resolved route
     */
    private ResolvedRoute resolveOr503(String routeHandle, String tenantId) {
        try {
            return rdc.resolveRouteHandle(routeHandle, tenantId);
        } catch (RouteResolutionException ex) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "ROUTE_RESOLVE_FAILED",
                    "Cannot resolve route handle", ex);
        }
    }

    /**
     * Extract the task id from a runtime response / SSE frame.
     * Accepts A2A shapes used in the wild: {@code result.id}, {@code result.taskId},
     * {@code result.task.id}, and nested {@code result.statusUpdate.taskId}
     * (FEAT-001 / status-update frames). Missing any of these left the owner
     * index unbound so tool/user-input resume failed with
     * {@code RESUME_OWNER_UNKNOWN}.
     *
     * @param response runtime JSON-RPC body or SSE frame
     * @return the extracted task id, or empty if not found / unparseable
     */
    Optional<String> extractTaskId(String response) {
        try {
            JsonNode root = mapper.readTree(response);
            JsonNode result = root.path("result");
            return text(result, "id")
                    .filter(s -> !s.isBlank())
                    .or(() -> text(result, "taskId").filter(s -> !s.isBlank()))
                    .or(() -> text(result.path("task"), "id").filter(s -> !s.isBlank()))
                    .or(() -> text(result.path("statusUpdate"), "taskId").filter(s -> !s.isBlank()));
        } catch (JsonProcessingException ex) {
            return Optional.empty();
        }
    }

    private static Optional<String> text(JsonNode parent, String field) {
        JsonNode node = parent.path(field);
        return (node.isMissingNode() || node.isNull()) ? Optional.empty() : Optional.of(node.asText());
    }

    /**
     * Weighted load-balancing selection from registry candidates (supplement info 1,
     * v0830). Picks one instance with probability proportional to its weight,
     * not always the first. Weight ≤0 is treated as 1 (excluded is the registry's job).
     *
     * @param candidates non-empty candidate list (caller checks empty)
     * @return the selected instance
     */
    public static AgentCardRoute selectByWeight(List<AgentCardRoute> candidates) {
        if (candidates.size() == 1) {
            return candidates.get(0);
        }
        int total = 0;
        for (AgentCardRoute c : candidates) {
            total += Math.max(c.weight(), 1);
        }
        int pick = ThreadLocalRandom.current().nextInt(total);
        int acc = 0;
        for (AgentCardRoute c : candidates) {
            acc += Math.max(c.weight(), 1);
            if (pick < acc) {
                return c;
            }
        }
        return candidates.get(candidates.size() - 1);
    }
}
