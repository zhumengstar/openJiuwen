/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.common.e2a.acp;

import com.openjiuwen.swarm.common.Version;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.HashSet;
import java.util.Set;
import java.util.ArrayList;

/**
 * ACP JSON-RPC result-object builders.
 *
 * <p>Mirrors Python's {@code jiuwenswarm.common.e2a.acp.protocol}: {@code initialize}, {@code session/new},
 * {@code session/list} (de-duplicated), and {@code prompt} results.
 *
 * @since 0.2.0
 */
public final class AcpProtocol {

    private AcpProtocol() {
    }

    /**
     * Build the {@code initialize} result (agentInfo, capabilities, authMethods).
     *
     * @return the result map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpInitializeResult() {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", 1);

        Map<String, Object> agentInfo = new LinkedHashMap<>();
        agentInfo.put("name", "jiuwenswarm");
        agentInfo.put("title", "JiuwenSwarm");
        agentInfo.put("version", Version.VERSION);
        result.put("agentInfo", agentInfo);

        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("loadSession", false);

        Map<String, Object> promptCaps = new LinkedHashMap<>();
        promptCaps.put("image", false);
        promptCaps.put("audio", false);
        promptCaps.put("embeddedContext", false);
        capabilities.put("promptCapabilities", promptCaps);

        Map<String, Object> sessionCaps = new LinkedHashMap<>();
        sessionCaps.put("list", new LinkedHashMap<>());
        capabilities.put("sessionCapabilities", sessionCaps);

        Map<String, Object> mcpCaps = new LinkedHashMap<>();
        mcpCaps.put("http", false);
        mcpCaps.put("sse", false);
        capabilities.put("mcpCapabilities", mcpCaps);

        result.put("agentCapabilities", capabilities);
        result.put("authMethods", List.of());
        return result;
    }

    /**
     * Build the {@code session/new} result.
     *
     * @param sessionId session id
     * @return the result map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpSessionNewResult(String sessionId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sessionId", sessionId == null ? "" : sessionId.strip());
        result.put("configOptions", List.of());
        return result;
    }

    /**
     * Build the {@code session/list} result (de-duplicated, non-blank session ids).
     *
     * @param sessionIds raw session ids
     * @return the result map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpSessionListResult(List<String> sessionIds) {
        List<Map<String, Object>> normalized = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (sessionIds != null) {
            for (String sid : sessionIds) {
                String trimmed = sid == null ? "" : sid.strip();
                if (trimmed.isEmpty() || seen.contains(trimmed)) {
                    continue;
                }
                seen.add(trimmed);
                normalized.add(Map.of("sessionId", trimmed));
            }
        }
        return Map.of("sessions", normalized);
    }

    /**
     * Build the {@code prompt} result.
     *
     * @param stopReason stop reason
     * @param userMessageId optional user-message id (included only when non-blank)
     * @return the result map
     * @since 0.2.0
     */
    public static Map<String, Object> buildAcpPromptResult(String stopReason, String userMessageId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("stopReason", stopReason);
        if (userMessageId != null && !userMessageId.isBlank()) {
            result.put("userMessageId", userMessageId.strip());
        }
        return result;
    }
}
