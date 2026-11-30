/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

/**
 * Raised when the caller's tenant does not match the tenant the route handle
 * belongs to. The governance layer projects this to the client-facing 400
 * {@code TENANT_SCOPE_VIOLATION} face with an audit record (FEAT-048 L2 §2.4),
 * never to a 503.
 *
 * @since 0.1.0
 */
public class TenantScopeViolationException extends RouteClientException {
    /**
     * Construct.
     *
     * @param message failure description
     */
    public TenantScopeViolationException(String message) {
        super(message);
    }
}
