/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.facade;

import com.openjiuwen.gateway.bus.BusForwarder;
import com.openjiuwen.gateway.governance.ErrorCodes;
import com.openjiuwen.gateway.governance.GovernanceContext;
import com.openjiuwen.gateway.governance.GovernanceException;
import com.openjiuwen.gateway.governance.MethodResultException;
import com.openjiuwen.gateway.governance.idempotency.IdempotencyRule;
import com.openjiuwen.gateway.obs.GovernanceAuditor;
import com.openjiuwen.gateway.path.PathSelector;
import com.openjiuwen.gateway.routing.Router;
import com.openjiuwen.gateway.sse.SseBridge;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Shared dispatch family for the root and path A2A entries (FEAT-011 L2 §4.1).
 * Runs G4 create idempotency, audits the governance pass, then fans out by
 * {@code method} and the presence of a non-blank {@code taskId}:
 * {@code GetTask} → inline dispatch (DIRECT {@code router.routeGet} / BUS
 * {@code forwardQuery}); {@code SubscribeToTask} → SSE bridge onto the
 * committed response; create-type (no taskId) → {@code forwardCreate} /
 * {@code forwardStreaming}; resume-type (taskId present) →
 * {@code forwardResume} — the resume branch sits before the path-mode check so
 * resume always uses the DIRECT sticky route.
 *
 * <p>Both entries (root {@code POST /a2a} and path
 * {@code POST /a2a/agents/{agentId}}) delegate here after
 * {@code GovernancePipeline.run}, so governance semantics cannot drift between
 * them; the error face (flat vs standard envelope) is decided by the entry
 * kind at the controller catch point.
 *
 * @since 0.2.0
 */
@Component
public class A2aDispatcher {
    private static final Logger LOG = LoggerFactory.getLogger(A2aDispatcher.class);

    private final IdempotencyRule idempotencyRule;
    private final GovernanceAuditor auditor;
    private final Router router;
    private final SseBridge sseBridge;
    private final PathSelector pathSelector;
    private final Optional<BusForwarder> busForwarder;

    /**
     * Construct.
     *
     * @param idempotencyRule G4 create idempotency
     * @param auditor         G5 governance auditor
     * @param router          direct-route router
     * @param sseBridge       SSE stream bridge
     * @param pathSelector    BUS/DIRECT path selector
     * @param busForwarder    BUS forwarder (empty when the BUS path is disabled)
     */
    public A2aDispatcher(IdempotencyRule idempotencyRule, GovernanceAuditor auditor, Router router,
                         SseBridge sseBridge, PathSelector pathSelector, Optional<BusForwarder> busForwarder) {
        this.idempotencyRule = idempotencyRule;
        this.auditor = auditor;
        this.router = router;
        this.sseBridge = sseBridge;
        this.pathSelector = pathSelector;
        this.busForwarder = busForwarder;
    }

    /**
     * Dispatch a governance-passed request: G4 first (create idempotency —
     * replay short-circuits with the recorded response), then the governance
     * pass audit, then the method fan-out.
     *
     * @param context  governance context after G1–G3 (agentId/taskId/messageId bound)
     * @param response servlet response (used to write SSE streams)
     * @return the sync response body wrapped in an Optional, or empty once an SSE
     *         stream has been written (the controller unwraps with {@code orElse(null)}
     *         per the Spring MVC self-handled contract)
     * @throws IOException if writing the SSE stream to the client fails (disconnect)
     */
    public Optional<Object> dispatch(GovernanceContext context, HttpServletResponse response) throws IOException {
        Optional<ResponseEntity<String>> replay;
        try {
            replay = resolveCreateIdempotency(context);
        } catch (GovernanceException ex) {
            auditor.auditRejected(context, ex);
            throw ex;
        }
        if (replay.isPresent()) {
            return Optional.of(replay.get());
        }
        auditor.auditPassed(context);
        // v0830 S6: GetTask query (read-only, no G4 idempotency)
        if ("GetTask".equals(context.method())) {
            if (pathSelector.isBus() && busForwarder.isPresent()) {
                return Optional.of(busForwarder.get().forwardQuery(context));
            }
            return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                    .body(router.routeGet(context)));
        }
        // v0830 S8: SubscribeToTask re-subscription (read-only, no G4 idempotency)
        if ("SubscribeToTask".equals(context.method())) {
            // SSE-committed → empty Optional (Spring MVC: null = response self-handled)
            return handleSubscribeToTask(context, response).map(body -> (Object) body);
        }
        if (context.taskId() == null) {
            return forwardCreate(context, response);
        }
        return forwardResume(context, response);
    }

    /**
     * Resolve create idempotency (G4): returns the replay response when the create is a safe
     * replay, throws a CONFLICT governance error on payload mismatch or an in-flight duplicate,
     * or returns empty to proceed to the create stages.
     *
     * @param context governance context (carries messageId + fingerprint)
     * @return the replay response, or empty to proceed
     */
    private Optional<ResponseEntity<String>> resolveCreateIdempotency(GovernanceContext context) {
        if (context.taskId() != null) {
            return Optional.empty();
        }
        IdempotencyRule.Decision idem = idempotencyRule.check(context.tenantId(), context.messageId(),
                context.idempotencyFingerprint());
        IdempotencyRule.Outcome outcome = idem.outcome();
        if (outcome == IdempotencyRule.Outcome.REPLAY) {
            return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(idem.result()));
        }
        if (outcome == IdempotencyRule.Outcome.CONFLICT) {
            throw new GovernanceException(HttpStatus.CONFLICT,
                    "IDEMPOTENCY_PAYLOAD_MISMATCH",
                    "Create idempotency key conflict: payload differs from the first attempt");
        }
        if (outcome == IdempotencyRule.Outcome.IN_FLIGHT_DUPLICATE) {
            throw new GovernanceException(HttpStatus.CONFLICT,
                    "IDEMPOTENCY_IN_FLIGHT",
                    "A create with this idempotency key is already in progress");
        }
        // NEW / SKIP: proceed to later stages
        return Optional.empty();
    }

    /**
     * Handle a SubscribeToTask re-subscription (v0830 S8, read-only, no G4 idempotency). Writes
     * the SSE stream directly and returns an empty {@link Optional} once committed (Spring MVC
     * contract: the caller returns {@code null} for a self-handled, committed response).
     *
     * @param context governance context (taskId bound)
     * @param response servlet response (used to write the SSE stream)
     * @return the sync JSON response when the BUS path surfaces an error body, or empty once an
     *         SSE stream has been written to the committed response
     * @throws IOException if writing the SSE stream to the client fails (disconnect)
     */
    private Optional<ResponseEntity<String>> handleSubscribeToTask(GovernanceContext context,
                                                                    HttpServletResponse response)
            throws IOException {
        if (pathSelector.isBus() && busForwarder.isPresent()) {
            Optional<String> errorBody = busForwarder.get().forwardSubscribe(context, response, sseBridge);
            if (errorBody.isPresent()) {
                return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                        .body(errorBody.get()));
            }
            // SSE committed — empty signals the caller to return null (Spring MVC contract)
            return Optional.empty();
        }
        // Direct: sticky lookup → runtime SubscribeToTask SSE
        try {
            Stream<String> frames = router.routeSubscribe(context);
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding("UTF-8");
            sseBridge.writeSse(response.getOutputStream(), frames);
        } catch (IOException ex) {
            // SSE disconnected (client/runtime) — response committed; log + close, no rethrow
            // (no G4 to abort — SubscribeToTask is read-only). SseBridge logged the bridge release.
            LOG.info("SubscribeToTask SSE closed after disconnect");
        }
        // SSE committed — empty signals the caller to return null (Spring MVC contract)
        return Optional.empty();
    }

    /**
     * Forward a create call: streaming (SSE) or sync (JSON), with idempotency complete/abort.
     *
     * @param context  governance context after G1–G4
     * @param response servlet response (used when streaming)
     * @return sync JSON body wrapped in an Optional, or empty when an SSE stream
     *         has been written
     * @throws IOException if writing the SSE stream fails
     */
    private Optional<Object> forwardCreate(GovernanceContext context, HttpServletResponse response) throws IOException {
        if (pathSelector.isBus() && busForwarder.isPresent()) {
            if ("SendStreamingMessage".equals(context.method())) {
                // FEAT-012 IN-4 BUS streaming: enqueue → poll ACCEPTED + STREAM_READY → SSE bridge.
                Optional<String> firstFrame = busForwarder.get().forwardStreaming(context, response, sseBridge);
                if (firstFrame.isEmpty()) {
                    // Spring MVC contract: empty tells the caller the SSE stream is already committed.
                    return Optional.empty();
                }
                String frame = firstFrame.get();
                idempotencyRule.complete(context.tenantId(), context.messageId(), frame);
                return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(frame));
            }
            // FEAT-012 BUS sync path: the blocking wait window + projection fold run inside BusForwarder,
            // which also completes/aborts G4 via G4BusWiring — skip the DIRECT router + G4 here.
            return Optional.of(busForwarder.get().forwardSync(context));
        }
        if ("SendStreamingMessage".equals(context.method())) {
            return forwardStreaming(context, response);
        }
        String runtimeResponse;
        try {
            runtimeResponse = router.routeCreate(context);
        } catch (GovernanceException ex) {
            idempotencyRule.abort(context.tenantId(), context.messageId());
            // DF-003: transport failure before taskId -> UNKNOWN (do NOT retry original create).
            // routeCreate throws FORWARD_FAILED only on transport failure (invokeSync IOException);
            // runtime method errors arrive as 200+JSON-RPC in the body (returned, not thrown).
            // Governance errors keep their face via the controller's decorate (dual error face).
            if ("FORWARD_FAILED".equals(ex.code())) {
                throw new MethodResultException(ErrorCodes.DIRECT_TRANSPORT_UNKNOWN,
                        "Runtime unreachable before taskId was obtained; create outcome unknown",
                        context.requestId());
            }
            throw ex;
        }
        idempotencyRule.complete(context.tenantId(), context.messageId(), runtimeResponse);
        return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(runtimeResponse));
    }

    /**
     * Stream SSE frames to the client; complete with first frame on success, abort on failure.
     *
     * @param context  governance context after G1–G4
     * @param response servlet response used to write {@code text/event-stream}
     * @return empty after the SSE stream has been committed (Spring MVC contract:
     *         the caller returns null for a self-handled response)
     * @throws IOException if writing the SSE stream fails
     */
    private Optional<Object> forwardStreaming(GovernanceContext context, HttpServletResponse response)
            throws IOException {
        String firstFrame;
        try {
            Stream<String> frames = router.routeStream(context);
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding("UTF-8");
            firstFrame = sseBridge.writeSse(response.getOutputStream(), frames);
        } catch (GovernanceException ex) {
            idempotencyRule.abort(context.tenantId(), context.messageId());
            // DF-003: openStream throws FORWARD_FAILED (transport) or RUNTIME_JSONRPC_ERROR (verbatim
            // runtime rejection). Convert only FORWARD_FAILED -> UNKNOWN; rethrow the rest verbatim.
            if ("FORWARD_FAILED".equals(ex.code())) {
                throw new MethodResultException(ErrorCodes.DIRECT_TRANSPORT_UNKNOWN,
                        "Runtime stream unreachable before taskId was obtained; create outcome unknown",
                        context.requestId());
            }
            throw ex;
        } catch (IOException ex) {
            // SSE disconnected (client Ctrl+C or runtime Connection-reset) — response is already
            // committed (text/event-stream), so rethrowing only produces a noisy Tomcat ERROR +
            // "no converter" WARN. Abort G4 (the create failed), log, and let Spring close the
            // response. SseBridge already logged the direction-specific bridge release.
            idempotencyRule.abort(context.tenantId(), context.messageId());
            LOG.info("SSE stream closed after disconnect");
            return Optional.empty();
        }
        String replayResult = firstFrame != null ? firstFrame
                : "{\"jsonrpc\":\"2.0\",\"result\":{\"status\":\"completed\"}}";
        idempotencyRule.complete(context.tenantId(), context.messageId(), replayResult);
        return Optional.empty();
    }

    /**
     * Forward a resume call to the original Task owner via the sticky index.
     *
     * <p>STREAMING 续跑（{@code SendStreamingMessage} + taskId）走 sticky 路由 + SSE 桥接
     * （{@link Router#routeResumeStream}），与流式创建同构；其余续跑走同步 JSON
     * （{@link Router#routeResume}）。
     *
     * <p>续跑（含 BUS 模式）统一走 DIRECT sticky 路由：续跑针对已有 taskId，sticky index
     * 在创建时已写入（BUS 创建于首个 taskId 投影处绑定），只需读 sticky 解析 owner runtime
     * 直接转发；不经过 BUS 控制面（无 control.forward → 投影轮询 → STREAM_READY），与同步
     * 续跑走 {@link Router#routeResume} 完全对称。runtime 原生支持
     * {@code SendStreamingMessage + taskId} 续跑（恢复过程以 SSE 返回）。
     *
     * @param context governance context with taskId bound
     * @param response servlet response (used to write the SSE stream for streaming resume)
     * @return sync JSON response from the sticky owner runtime wrapped in an Optional,
     *         or empty once an SSE stream has been written
     * @throws IOException if writing the SSE stream to the client fails (disconnect)
     */
    private Optional<Object> forwardResume(GovernanceContext context, HttpServletResponse response) throws IOException {
        if ("SendStreamingMessage".equals(context.method())) {
            // 流式续跑：sticky 路由 + SSE 桥接。续跑针对已有 taskId，走 DIRECT sticky 路由
            // （与同步续跑 routeResume 对称）；不走 BUS 控制面（续跑不产生新 STREAM_READY，
            // 故无需 control.forward → 投影轮询）。BUS 创建已在首个 taskId 投影写入 stickyIndex。
            // runtime 原生支持 SendStreamingMessage + taskId（对话接口输入与输出.md §恢复请求）。
            Stream<String> frames = router.routeResumeStream(context);
            response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
            response.setCharacterEncoding("UTF-8");
            sseBridge.writeSse(response.getOutputStream(), frames);
            // Spring MVC contract: empty tells the caller the SSE stream is already committed.
            return Optional.empty();
        }
        return Optional.of(ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body(router.routeResume(context)));
    }
}
