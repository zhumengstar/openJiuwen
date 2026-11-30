/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.agent_adapter;

import com.openjiuwen.core.foundation.store.base_embedding.EmbeddingConfig;
import com.openjiuwen.harness.rails.memory.CodingMemoryRail;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;

/**
 * CodingMemory rail builder + plan-mode tool allow-lists.
 *
 * <p>Mirrors the small free functions and constants at the top of
 * Python's
 * {@code jiuwenswarm/server/runtime/agent_adapter/interface_code.py}
 * (1,729 lines). It resolves the project-scoped memory directory and
 * converts JiuwenSwarm's embedding configuration to the public Agent
 * Runtime Java {@link EmbeddingConfig} used by {@link CodingMemoryRail}.
 *
 * @since 0.2.5
 */
public final class CodingMemoryRailBuilder {

    private static final Logger LOG = LoggerFactory.getLogger(CodingMemoryRailBuilder.class);

    /** Plan-mode allowed tools for code mode. Mirrors Python's _CODE_PLAN_ALLOWED_TOOLS. */
    public static final List<String> CODE_PLAN_ALLOWED_TOOLS = List.of(
            "enter_plan_mode",
            "exit_plan_mode");

    private CodingMemoryRailBuilder() {
    }

    /**
     * Resolve the app-owned CodingMemory directory scoped by project.
     *
     * <p>Mirrors Python's {@code _resolve_coding_memory_dir}. The actual
     * underlying call to
     * {@code resolve_project_coding_memory_dir} lands in a follow-up
     * commit once the Python-side helper has been ported; for now
     * we return a deterministic path under
     * {@code <agent_workspace_dir>/.coding_memory} when no project_dir
     * is supplied, and
     * {@code <project_dir>/.coding_memory} when one is.
     */
    public static String resolveCodingMemoryDir(String projectDir, String agentWorkspaceDir) {
        java.nio.file.Path base = (agentWorkspaceDir == null || agentWorkspaceDir.isEmpty())
                ? java.nio.file.Paths.get(".")
                : java.nio.file.Paths.get(agentWorkspaceDir);
        if (projectDir == null || projectDir.isEmpty()) {
            return base.resolve(".coding_memory").toString();
        }
        return java.nio.file.Paths.get(projectDir).resolve(".coding_memory").toString();
    }

    /**
     * Determine whether the supplied embedding config is complete
     * (api_key, base_url, model all non-empty). Mirrors Python's
     * inline check in {@code create_coding_memory_rail}.
     */
    public static boolean isEmbeddingConfigComplete(Map<String, Object> embedConfig) {
        if (embedConfig == null) {
            return false;
        }
        String apiKey = asString(embedConfig.get("embed_api_key"));
        String baseUrl = asString(embedConfig.get("embed_base_url"));
        if (baseUrl == null || baseUrl.isEmpty()) {
            baseUrl = asString(embedConfig.get("embed_api_base"));
        }
        String model = asString(embedConfig.get("embed_model"));
        return apiKey != null && !apiKey.isEmpty()
                && baseUrl != null && !baseUrl.isEmpty()
                && model != null && !model.isEmpty();
    }

    /**
     * Extract an {@code embed_config} dict from a runtime config and
     * normalise the field names. Mirrors Python's
     * {@code create_coding_memory_rail}.
     */
    public static Map<String, Object> extractEmbedConfig(Map<String, Object> config) {
        if (!(config instanceof Map<?, ?> m)) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) m;
        Object embed = typed.get("embed");
        if (!(embed instanceof Map<?, ?> em)) {
            return Map.of();
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = (Map<String, Object>) em;
        return result;
    }

    /**
     * Build the concrete runtime {@link CodingMemoryRail}. An incomplete
     * embedding configuration deliberately selects the runtime's local
     * fallback by passing {@code null}; it is not treated as a fabricated
     * successful external embedding configuration.
     */
    public static CodingMemoryRail buildCodingMemoryRail(String projectDir,
                                                           String agentWorkspaceDir,
                                                           Map<String, Object> config) {
        Map<String, Object> embed = extractEmbedConfig(config);
        EmbeddingConfig embeddingConfig = null;
        if (!isEmbeddingConfigComplete(embed)) {
            LOG.warn("CodingMemoryRail: incomplete embedding config; "
                    + "registering tools with memory fallback provider");
        } else {
            String baseUrl = asString(embed.get("embed_base_url"));
            if (baseUrl == null || baseUrl.isBlank()) {
                baseUrl = asString(embed.get("embed_api_base"));
            }
            embeddingConfig = new EmbeddingConfig(asString(embed.get("embed_model")),
                    baseUrl, asString(embed.get("embed_api_key")));
        }
        String resolvedDir = resolveCodingMemoryDir(projectDir, agentWorkspaceDir);
        return new CodingMemoryRail(resolvedDir, embeddingConfig, "cn");
    }

    private static String asString(Object v) {
        return v == null ? null : String.valueOf(v);
    }

}
