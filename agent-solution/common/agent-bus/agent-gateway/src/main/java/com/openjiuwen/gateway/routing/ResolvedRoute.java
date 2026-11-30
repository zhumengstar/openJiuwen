/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

/**
 * Forward-layer-only resolution of an opaque {@code routeHandle} to the target
 * runtime's physical endpoint and A2A interface path. Never returned to the
 * client / agent (FEAT-011 L2 §4.5.2, FEAT-016 §2.3.2 RouteResolution).
 *
 * <p>{@code routeKey} is the runtime's A2A entry path carried in the Agent Card's
 * JSON-RPC interface and persisted by RDC (issue #218: the interface path must
 * survive RDC → Gateway so the gateway stops assuming every runtime serves
 * {@code /a2a}). It may be {@code null} when an RDC resolve response does not
 * carry it — the runtime client then falls back to the standard {@code /a2a} entry.
 *
 * @param endpointUrl runtime endpoint (scheme://host[:port], pathless)
 * @param routeKey    runtime A2A interface path (slash-prefixed), or {@code null}
 *                    for the standard {@code /a2a} entry
 * @since 0.1.0
 */
public record ResolvedRoute(String endpointUrl, String routeKey) {

    /**
     * Backward-compat constructor for RDC resolve responses without a routeKey
     * (defaults to the standard {@code /a2a} entry at call time).
     *
     * @param endpointUrl runtime endpoint (scheme://host[:port], pathless)
     */
    public ResolvedRoute(String endpointUrl) {
        this(endpointUrl, null);
    }
}
