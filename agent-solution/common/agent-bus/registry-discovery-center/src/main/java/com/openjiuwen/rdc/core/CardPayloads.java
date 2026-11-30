/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.rdc.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * Shared A1 card validation for the backend adapters (FEAT-048 L2 §3.3):
 * the unified registration face requires well-formed JSON carrying a textual
 * {@code name} equal to the registered agentId — the identity invariant both
 * the self store and the Nacos card face index by.
 *
 * @since 0.1.0 (2026)
 */
public final class CardPayloads {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private CardPayloads() {
        throw new IllegalStateException("utility class");
    }

    /**
     * Validates the submitted card (FEAT-048 A1 contract): well-formed JSON,
     * carries a textual {@code name}, and that name equals the agentId.
     *
     * @param cardJson the submitted card JSON
     * @param agentId the registered agent identifier
     * @return the validated card name
     * @throws RegistryApiException INVALID_ARGUMENT on any violation
     */
    public static String requireCardName(String cardJson, String agentId) {
        if (cardJson == null || cardJson.isBlank()) {
            throw RegistryApiException.invalidArgument(
                    "agentCardJson is required on the unified registration face");
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(cardJson);
        } catch (JsonProcessingException e) {
            throw RegistryApiException.invalidArgument(
                    "agentCardJson is not valid JSON: " + e.getOriginalMessage());
        }
        JsonNode name = root.get("name");
        if (name == null || !name.isTextual() || name.asText().isBlank()) {
            throw RegistryApiException.invalidArgument("agent card must carry a textual 'name' field");
        }
        if (!agentId.equals(name.asText())) {
            throw RegistryApiException.invalidArgument("card name '" + name.asText()
                    + "' must equal the registered agentId '" + agentId + "'");
        }
        return name.asText();
    }

    /**
     * Reads the business version from the submitted card without failing on its
     * absence: the release face fills its default, and the endpoint face
     * follows the same resolution so both faces stay version-aligned.
     *
     * @param cardJson the submitted card JSON
     * @return the textual {@code version}, or empty when absent, non-textual or blank
     */
    public static Optional<String> readCardVersion(String cardJson) {
        if (cardJson == null || cardJson.isBlank()) {
            return Optional.empty();
        }
        JsonNode root;
        try {
            root = MAPPER.readTree(cardJson);
        } catch (JsonProcessingException e) {
            // already validated by requireCardName in the registration flow
            return Optional.empty();
        }
        JsonNode version = root.get("version");
        if (version == null || !version.isTextual() || version.asText().isBlank()) {
            return Optional.empty();
        }
        return Optional.of(version.asText());
    }
}
