/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.direct;

import java.util.stream.Stream;

/**
 * Gateway's outbound port to agent-runtime's A2A entry — the interface path
 * ({@code routeKey}) resolved from RDC, e.g. {@code /a2a} or {@code /a2a/v1}
 * (FEAT-011 L2 §4.5.3 / §4.10 edge I-03, FEAT-001; issue #218 — the gateway
 * must not assume {@code /a2a}). The 730 default implementation forwards over
 * HTTP/SSE; tests stub this port. The gateway forwards the A2A body opaquely —
 * no business-semantic parsing (FEAT-011 L2 §0.2 OUT-7, §4.10 GW-RT-8).
 *
 * <p>Streaming support ({@code SendStreamingMessage} / SSE bridging) is added
 * in the S2-SSE slice; this interface currently declares the synchronous path
 * only and grows as later slices require.
 *
 * @since 0.1.0
 */
public interface AgentRuntimeClient {
    /**
     * Forward a synchronous {@code SendMessage} to the resolved runtime endpoint
     * and return the runtime's JSON-RPC response body (forwarded opaquely).
     *
     * @param endpointUrl resolved runtime endpoint (scheme://host[:port], pathless)
     * @param routeKey    runtime A2A interface path (e.g. {@code /a2a/v1}); {@code null}
     *                    / blank falls back to the standard {@code /a2a} entry
     * @param jsonRpcBody A2A JSON-RPC envelope, forwarded verbatim (the gateway does not
     *                    rewrite business params — hosted runtimes reject injected
     *                    {@code params.tenant})
     * @return runtime's JSON-RPC response body
     */
    String invokeSync(String endpointUrl, String routeKey, String jsonRpcBody);

    /**
     * Open the runtime streaming entry and return a lazy stream of SSE data
     * frames (FEAT-011 L2 §4.10 AC-RT-2 / §4 P3b). The gateway bridges these
     * frames to the client without generating or caching tokens. Closing the
     * returned stream releases the downstream connection (client disconnect).
     *
     * @param endpointUrl resolved runtime endpoint (scheme://host[:port], pathless)
     * @param routeKey    runtime A2A interface path (e.g. {@code /a2a/v1}); {@code null}
     *                    / blank falls back to the standard {@code /a2a} entry
     * @param jsonRpcBody A2A JSON-RPC envelope, forwarded verbatim (the gateway does not
     *                    rewrite business params — hosted runtimes reject injected
     *                    {@code params.tenant})
     * @return lazy stream of SSE data payloads
     */
    Stream<String> openStream(String endpointUrl, String routeKey, String jsonRpcBody);

    /**
     * Open a streaming subscription to an existing runtime Task by its stream reference
     * (FEAT-012 IN-4 BUS streaming: after INVOCATION_STREAM_READY, the gateway connects
     * point-to-point to the runtime's A2A SSE via SubscribeToTask + X-OpenJiuwen-Stream-Ref
     * header). The streamRef is an opaque auth token from the STREAM_READY projection;
     * the runtime's StreamReferenceSubscriptionAspect validates it before opening the SSE channel.
     *
     * @param endpointUrl resolved runtime endpoint (scheme://host[:port], pathless)
     * @param routeKey    runtime A2A interface path (e.g. {@code /a2a/v1}); {@code null}
     *                    / blank falls back to the standard {@code /a2a} entry
     * @param streamRef opaque stream-reference auth token from INVOCATION_STREAM_READY projection
     * @param taskId runtime Task id (from INVOCATION_ACCEPTED projection)
     * @param tenantId authoritative tenant
     * @return lazy stream of SSE data payloads
     */
    Stream<String> openStreamByRef(String endpointUrl, String routeKey, String streamRef,
                                   String taskId, String tenantId);
}
