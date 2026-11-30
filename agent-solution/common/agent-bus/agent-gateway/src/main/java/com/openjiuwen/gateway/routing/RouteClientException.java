/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

/**
 * Base type for the failures the RDC route client face raises (FEAT-048 v2):
 * request-scoped violations ({@link MalformedRouteHandleException},
 * {@link TenantScopeViolationException}), a missing registered card
 * ({@link AgentCardNotFoundException}) and availability / protocol faults
 * ({@link RouteResolutionException}). Test doubles inject failures through
 * this common type so the concrete class — and with it the gateway's error
 * projection — is preserved without widening to a raw RuntimeException.
 *
 * @since 0.2.0
 */
public class RouteClientException extends RuntimeException {
    /**
     * Construct with a detail message.
     *
     * @param message detail message
     */
    public RouteClientException(String message) {
        super(message);
    }

    /**
     * Construct with a detail message and cause.
     *
     * @param message detail message
     * @param cause underlying cause
     */
    public RouteClientException(String message, Throwable cause) {
        super(message, cause);
    }
}
