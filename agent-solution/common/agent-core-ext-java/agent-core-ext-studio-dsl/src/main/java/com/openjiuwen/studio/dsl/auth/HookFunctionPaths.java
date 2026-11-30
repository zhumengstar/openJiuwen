/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import java.util.Map;

/**
 * Reads IR {@code configs.plugin_dependency.hook_function} paths (diagnostic only — never loaded).
 *
 * @since 0.1.1
 */
public final class HookFunctionPaths {
    /**
     * ROLE_PLUGIN_AUTH field.
     */
    public static final String ROLE_PLUGIN_AUTH = "plugin_auth";

    /**
     * ROLE_MCP_AUTH field.
     */
    public static final String ROLE_MCP_AUTH = "mcp_auth";

    /**
     * Creates a new HookFunctionPaths instance.
     */
    private HookFunctionPaths() {
        throw new AssertionError("no HookFunctionPaths instances");
    }

    /**
     * plugin auth path.
     *
     * @param configs {@code Map<String, Object>} value
     * @return String result
     */
    public static String pluginAuthPath(Map<String, Object> configs) {
        return pathOf(configs, ROLE_PLUGIN_AUTH);
    }

    /**
     * mcp auth path.
     *
     * @param configs {@code Map<String, Object>} value
     * @return String result
     */
    public static String mcpAuthPath(Map<String, Object> configs) {
        return pathOf(configs, ROLE_MCP_AUTH);
    }

    /**
     * has plugin auth.
     *
     * @param configs {@code Map<String, Object>} value
     * @return boolean result
     */
    public static boolean hasPluginAuth(Map<String, Object> configs) {
        return !pluginAuthPath(configs).isBlank();
    }

    /**
     * has mcp auth.
     *
     * @param configs {@code Map<String, Object>} value
     * @return boolean result
     */
    public static boolean hasMcpAuth(Map<String, Object> configs) {
        return !mcpAuthPath(configs).isBlank();
    }

    /**
     * path of.
     *
     * @param configs Map<String, Object> value
     * @param role String value
     * @return String result
     */
    @SuppressWarnings("unchecked")
    private static String pathOf(Map<String, Object> configs, String role) {
        if (configs == null || configs.isEmpty()) {
            return "";
        }
        Object dep = configs.get("plugin_dependency");
        if (!(dep instanceof Map<?, ?> depMap)) {
            return "";
        }
        Object hook = depMap.get("hook_function");
        if (!(hook instanceof Map<?, ?> hookMap)) {
            return "";
        }
        Object path = hookMap.get(role);
        return path == null ? "" : String.valueOf(path).trim();
    }
}
