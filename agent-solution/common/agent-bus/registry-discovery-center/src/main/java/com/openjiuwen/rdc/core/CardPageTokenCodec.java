/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

/**
 * Opaque continuation token for D3 card-directory paging (FEAT-048 L2
 * §2.1): keyset pagination by agentId, tenant-bound so a token captured by
 * another tenant is rejected. The payload is base64url JSON.
 *
 * @since 0.1.0 (2026)
 */
public final class CardPageTokenCodec {
    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER =
            new com.fasterxml.jackson.databind.ObjectMapper();

    private CardPageTokenCodec() {
        throw new IllegalStateException("utility class");
    }

    /**
     * Encodes the next-page token for one tenant.
     *
     * @param tenantId the tenant the page belongs to
     * @param lastAgentId the last agentId of the served page (exclusive keyset bound)
     * @return the opaque token, never null
     */
    public static String encode(String tenantId, String lastAgentId) {
        try {
            com.fasterxml.jackson.databind.node.ObjectNode node = MAPPER.createObjectNode();
            node.put("tenantId", tenantId);
            node.put("lastAgentId", lastAgentId);
            return java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(MAPPER.writeValueAsBytes(node));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Failed to encode the card-page continuation token", e);
        }
    }

    /**
     * Decodes a continuation token and verifies it belongs to the caller
     * tenant.
     *
     * @param token the pass-through token
     * @param tenantId the caller tenant
     * @return the exclusive keyset bound (the last served agentId)
     * @throws IllegalArgumentException when the token is malformed or bound
     *         to another tenant
     */
    public static String decode(String token, String tenantId) {
        com.fasterxml.jackson.databind.JsonNode node;
        try {
            byte[] payload = java.util.Base64.getUrlDecoder().decode(token);
            node = MAPPER.readTree(payload);
        } catch (IllegalArgumentException | java.io.IOException e) {
            throw new IllegalArgumentException("continuation token is malformed", e);
        }
        com.fasterxml.jackson.databind.JsonNode tokenTenant = node.get("tenantId");
        com.fasterxml.jackson.databind.JsonNode lastAgent = node.get("lastAgentId");
        if (tokenTenant == null || !tokenTenant.isTextual() || lastAgent == null || !lastAgent.isTextual()) {
            throw new IllegalArgumentException("continuation token is missing required fields");
        }
        if (!tokenTenant.asText().equals(tenantId)) {
            throw new IllegalArgumentException("continuation token does not belong to the caller tenant");
        }
        return lastAgent.asText();
    }
}
