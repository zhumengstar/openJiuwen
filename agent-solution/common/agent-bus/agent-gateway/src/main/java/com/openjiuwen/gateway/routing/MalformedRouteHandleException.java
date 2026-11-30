/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

/**
 * Raised when a route handle cannot be accepted as-is — malformed content or a
 * blank discovery target. The governance layer projects this to the client-facing
 * 400 {@code ROUTE_HANDLE_INVALID} face (FEAT-048 L2 §2.4), never to a 503.
 *
 * @since 0.1.0
 */
public class MalformedRouteHandleException extends RouteClientException {
    /**
     * Construct.
     *
     * @param message failure description
     */
    public MalformedRouteHandleException(String message) {
        super(message);
    }

    /**
     * Construct.
     *
     * @param message failure description
     * @param cause   underlying cause
     */
    public MalformedRouteHandleException(String message, Throwable cause) {
        super(message, cause);
    }
}
