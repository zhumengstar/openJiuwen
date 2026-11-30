/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.gateway.discovery;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.openjiuwen.gateway.governance.GovernanceException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Single rewrite point for AgentCard discovery (FEAT-011 L2 §4.7). Rewrites
 * every JSONRPC transport interface url in the registry card — the legacy
 * top-level {@code url} plus the {@code interfaces} / {@code supportedInterfaces} /
 * {@code additionalInterfaces} entries — to {@code gateway.public-base-url}/a2a/agents/{agentId},
 * so standard SDK clients (whose request address always comes from the card's
 * AgentInterface) call the gateway path entry. All other fields (name / description /
 * version / capabilities / skills / securitySchemes ...) pass through untouched; the
 * registered original card in RDC is never modified.
 *
 * <p>The rewrite is idempotent: hosted registration cards already carry the
 * path-style named view, and re-applying the rewrite reproduces the same url.
 *
 * @since 0.2.0
 */
@Component
public class AgentCardRewriter {
    private final ObjectMapper mapper = new ObjectMapper();
    private final String publicBaseUrl;

    /**
     * Construct.
     *
     * @param publicBaseUrl gateway public base url ({@code gateway.public-base-url};
     *                      required when the discovery endpoint is enabled)
     */
    public AgentCardRewriter(@Value("${gateway.public-base-url:}") String publicBaseUrl) {
        this.publicBaseUrl = publicBaseUrl;
    }

    /**
     * Rewrite the call addresses of a registry card copy.
     *
     * @param registryCardJson the card JSON as read from the registry (v2 D2 read-card)
     * @param agentId          logical agent id (rewritten target path segment)
     * @return the rewritten card JSON (same field order, additive-free)
     * @throws GovernanceException 503 {@code DISCOVERY_UNAVAILABLE} when the public base
     *             url is not configured, or 503 {@code RDC_UNAVAILABLE} when the registry
     *             body is not a JSON object / not valid JSON
     */
    public String rewrite(String registryCardJson, String agentId) {
        String target = targetUrl(agentId);
        try {
            JsonNode root = mapper.readTree(registryCardJson);
            if (!(root instanceof ObjectNode card)) {
                throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                        "Agent card returned by the registry is not a JSON object");
            }
            if (card.hasNonNull("url") && !card.get("url").asText().isBlank()) {
                card.put("url", target);
            }
            rewriteInterfaces(card, "interfaces", target);
            rewriteInterfaces(card, "supportedInterfaces", target);
            rewriteInterfaces(card, "additionalInterfaces", target);
            return mapper.writeValueAsString(card);
        } catch (JsonProcessingException ex) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "RDC_UNAVAILABLE",
                    "Agent card returned by the registry is not valid JSON");
        }
    }

    /**
     * Build the gateway path-entry url for the agent, failing fast when the
     * deployment did not configure the public base url.
     *
     * @param agentId logical agent id
     * @return {public-base-url}/a2a/agents/{agentId}
     */
    private String targetUrl(String agentId) {
        if (publicBaseUrl == null || publicBaseUrl.isBlank()) {
            throw new GovernanceException(HttpStatus.SERVICE_UNAVAILABLE, "DISCOVERY_UNAVAILABLE",
                    "Gateway public base url is not configured for the discovery endpoint");
        }
        String base = publicBaseUrl.endsWith("/")
                ? publicBaseUrl.substring(0, publicBaseUrl.length() - 1)
                : publicBaseUrl;
        return base + "/a2a/agents/" + agentId;
    }

    /**
     * Rewrite the url of every JSONRPC transport entry in an interface list
     * ({@code interfaces} / {@code additionalInterfaces}). Entries without a
     * transport field are treated as JSONRPC (the A2A default transport).
     *
     * @param card   parsed card node (mutated in place)
     * @param field  interface list field name
     * @param target rewritten gateway url
     */
    private void rewriteInterfaces(ObjectNode card, String field, String target) {
        JsonNode list = card.get(field);
        if (!(list instanceof ArrayNode interfaces)) {
            return;
        }
        for (int i = 0; i < interfaces.size(); i++) {
            JsonNode entry = interfaces.get(i);
            if (entry instanceof ObjectNode iface && isJsonRpcTransport(iface)
                    && iface.hasNonNull("url") && !iface.get("url").asText().isBlank()) {
                iface.put("url", target);
            }
        }
    }

    /**
     * Whether an interface entry addresses the JSONRPC transport.
     *
     * @param iface interface entry node
     * @return true when the transport binding (the A2A v0.3 {@code protocolBinding}
     *         or the legacy {@code transport} field) is absent / blank / JSONRPC
     */
    private static boolean isJsonRpcTransport(ObjectNode iface) {
        JsonNode binding = iface.get("protocolBinding");
        if (binding != null && !binding.isNull() && !binding.asText().isBlank()) {
            return "JSONRPC".equalsIgnoreCase(binding.asText());
        }
        JsonNode transport = iface.get("transport");
        if (transport == null || transport.isNull() || transport.asText().isBlank()) {
            return true;
        }
        return "JSONRPC".equalsIgnoreCase(transport.asText());
    }
}
