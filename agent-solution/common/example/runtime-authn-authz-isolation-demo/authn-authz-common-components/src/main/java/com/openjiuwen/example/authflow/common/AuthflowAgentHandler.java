/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.example.authflow.common;

import com.openjiuwen.service.adapters.agentcore.ext.agentfw.JiuwenCoreAgentExtHandler;
import com.openjiuwen.service.spec.dto.QueryResponse;
import com.openjiuwen.service.spec.dto.ServeRequest;
import com.openjiuwen.service.spec.spi.AgentHandler;
import com.openjiuwen.service.spec.spi.QueryStreamObserver;

/**
 * Handler wrapper that publishes the served request's identity to rails.
 *
 * <p>The runtime's {@link JiuwenCoreAgentExtHandler} is a plain {@link AgentHandler} bean;
 * this subclass opens an {@link IdentityScope} around the query so the demo rails can
 * resolve the caller from the conversation id on agent-core's own threads — the same
 * pattern the runtime uses for its guardrail audit scope.</p>
 *
 * @since 2026-10-21
 */
public class AuthflowAgentHandler extends JiuwenCoreAgentExtHandler {
    private final String namespace;

    /**
     * Creates the handler.
     *
     * @param agent the deep agent the runtime serves
     * @param namespace owning app id used in {@link IdentityScope}
     */
    public AuthflowAgentHandler(Object agent, String namespace) {
        super(agent);
        this.namespace = namespace;
    }

    @Override
    public void streamQuery(ServeRequest request, QueryStreamObserver observer) {
        try (IdentityScope scope = IdentityScope.open(namespace, request)) {
            super.streamQuery(request, observer);
        }
    }

    @Override
    public QueryResponse query(ServeRequest request) {
        try (IdentityScope scope = IdentityScope.open(namespace, request)) {
            return super.query(request);
        }
    }
}
