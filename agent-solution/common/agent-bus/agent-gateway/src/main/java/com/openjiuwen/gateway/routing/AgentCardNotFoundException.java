/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.routing;

/**
 * No AgentCard is registered for the requested agent (RDC unified API v2
 * read-card miss, FEAT-011 L2 §2.9 discovery data source). Carries no
 * permission semantics — the discovery endpoint surfaces it as a same-shape
 * 404 without an existence hint.
 *
 * @since 0.2.0
 */
public class AgentCardNotFoundException extends RouteClientException {
    private static final long serialVersionUID = 1L;

    /**
     * Construct.
     *
     * @param message failure description
     */
    public AgentCardNotFoundException(String message) {
        super(message);
    }
}
