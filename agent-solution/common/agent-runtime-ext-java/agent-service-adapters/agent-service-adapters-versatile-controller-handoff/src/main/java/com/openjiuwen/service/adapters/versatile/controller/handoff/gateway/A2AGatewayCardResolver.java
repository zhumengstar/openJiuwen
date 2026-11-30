/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.service.adapters.versatile.controller.handoff.gateway;

import com.openjiuwen.service.adapters.versatile.controller.handoff.autoconfigure.A2AGatewayProperties;
import com.openjiuwen.service.app.controller.a2a.client.RemoteAgentCardResolver;

/**
 * A2A gateway card URL resolver: substitutes the {@code {agentCard}}
 * placeholder in {@link A2AGatewayProperties#getJsonRpcPath()} with the
 * resolved handoff target agentId to produce the gateway JSON-RPC endpoint
 * URL ({@code baseUrl + "/a2a/" + agentId} by default).
 *
 * <p>The gateway routing mode does not fetch a real Agent Card from the
 * gateway — the caller builds an ephemeral card per agentId instead (see
 * {@code A2AGatewayRemoteAgentCaller.buildEphemeralCard}). Consequently
 * {@link #resolveCardUrl(String)} always returns the empty string; the method
 * is implemented only to satisfy the {@link RemoteAgentCardResolver}
 * contract.
 *
 * @since 0.1.0
 */
public class A2AGatewayCardResolver implements RemoteAgentCardResolver {
    private static final String PLACEHOLDER = "{agentCard}";

    private final A2AGatewayProperties properties;

    /**
     * Constructs the resolver.
     *
     * @param properties the gateway properties
     */
    public A2AGatewayCardResolver(A2AGatewayProperties properties) {
        this.properties = properties;
    }

    /**
     * Always returns the empty string: the gateway caller uses an ephemeral
     * Agent Card and never fetches one over HTTP.
     *
     * @param agentId the handoff target agent identifier (ignored)
     * @return the empty string, since the gateway caller never fetches a card URL
     */
    @Override
    public String resolveCardUrl(String agentId) {
        return "";
    }

    @Override
    public String resolveJsonRpcUrl(String agentId) {
        return substitute(agentId, properties.getBaseUrl(), properties.getJsonRpcPath());
    }

    @Override
    public boolean supported(String agentId) {
        return agentId != null && !agentId.isBlank()
                && properties.getBaseUrl() != null && !properties.getBaseUrl().isBlank();
    }

    private static String substitute(String agentId, String baseUrl, String pathTemplate) {
        if (agentId == null || agentId.isBlank() || baseUrl == null || baseUrl.isBlank()
                || pathTemplate == null) {
            return "";
        }
        String base = baseUrl.replaceAll("/$", "");
        String path = pathTemplate.replace(PLACEHOLDER, agentId);
        return base + path;
    }
}
