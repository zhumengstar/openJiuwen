/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */

package com.openjiuwen.swarm.agents.harness.common.tools;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * MCP toolkit aggregator for openjiuwen tools.
 *
 * <p>Mirrors Python {@code jiuwenswarm.agents.harness.common.tools.mcp_toolkits}.
 *
 * <p>Aggregates the MCP-style tools ({@code mcp_exec_command},
 * {@code mcp_free_search}, {@code mcp_paid_search}, {@code mcp_fetch_webpage})
 * into a single list for registration in the Runner.
 *
 * <p><b>Deferred dependencies:</b> The individual tool classes
 * ({@link CommandTools}, {@code SearchTools}, {@code WebFetchTools}) are being
 * translated by background agents. This class references them by name; until
 * those files exist, the getters will return empty lists.
 */
public final class McpToolkits {

    private static final Logger LOG = LoggerFactory.getLogger(McpToolkits.class);

    private McpToolkits() {
    }

    /**
     * Return {@code true} when any paid search API key is configured.
     *
     * @return {@code true} if a paid search key is present
     */
    private static boolean hasPaidSearchApiKey() {
        return System.getenv("BOCHA_API_KEY") != null
                || System.getenv("PERPLEXITY_API_KEY") != null
                || System.getenv("SERPER_API_KEY") != null
                || System.getenv("JINA_API_KEY") != null;
    }

    /**
     * Parse a boolean environment flag.
     *
     * @param name    the env var name
     * @param def     the default value when unset
     * @return the parsed boolean
     */
    private static boolean envFlag(String name, boolean def) {
        String raw = System.getenv(name);
        if (raw == null || raw.trim().isEmpty()) {
            return def;
        }
        String s = raw.trim().toLowerCase();
        return s.equals("1") || s.equals("true") || s.equals("yes") || s.equals("on") || s.equals("enabled");
    }

    /**
     * Return {@code true} when free search (DDG or Bing) is enabled.
     *
     * @return {@code true} if free search is enabled
     */
    private static boolean isFreeSearchEnabled() {
        return envFlag("FREE_SEARCH_DDG_ENABLED", false)
                || envFlag("FREE_SEARCH_BING_ENABLED", false);
    }

    /**
     * Return all MCP toolkit tools for registration in Runner.
     *
     * <p>The returned list is built dynamically based on which search keys
     * are configured. The actual tool objects are obtained from the
     * individual toolkit classes ({@link CommandTools}, etc.).
     *
     * @return a list of tool objects (may be empty if dependencies are not yet available)
     */
    public static List<Object> getMcpTools() {
        List<Object> tools = new ArrayList<>();
        // TODO: once SearchTools and WebFetchTools are translated, add:
        //  if (hasPaidSearchApiKey()) tools.add(SearchTools.mcpPaidSearch());
        //  if (isFreeSearchEnabled()) tools.add(SearchTools.mcpFreeSearch());
        //  tools.add(WebFetchTools.mcpFetchWebpage());
        //  tools.add(CommandTools.mcpExecCommand());
        if (hasPaidSearchApiKey()) {
            LOG.debug("[McpToolkits] paid search API key detected — will add mcp_paid_search");
        }
        if (isFreeSearchEnabled()) {
            LOG.debug("[McpToolkits] free search enabled — will add mcp_free_search");
        }
        LOG.warn("[McpToolkits] getMcpTools() returns empty list — tool classes not yet wired");
        return tools;
    }
}
