/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.auth;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.logging.Logger;

/**
 * Entry used by {@code FlowApiEngine} / {@code FlowMcpEngine} before outbound calls.
 *
 * <p>Fixed {@link IamPluginAuth} / {@link OauthMcpAuth} only — no SPI, no Python load.
 *
 * <p>Failure tolerance mirrors the Python oracle: {@code restful_api_new.py} /
 * {@code mcpapi.py} only {@code logger.error} a failing auth hook and continue, so the request is
 * still issued without the auth header. Java keeps that behaviour behind IR
 * {@code exceptionEnable} (errIgnore): tolerated → WARN + unauthenticated request, not tolerated →
 * the cause-specific {@link AuthHookException} propagates.
 *
 * @since 0.1.1
 */
public final class AuthHookApplicator {
    private static final Logger LOG = Logger.getLogger(AuthHookApplicator.class.getName());
    private static volatile IamPluginAuth iam = new IamPluginAuth();
    private static volatile OauthMcpAuth oauth = new OauthMcpAuth();

    /**
     * Creates a new AuthHookApplicator instance.
     */
    private AuthHookApplicator() {
        throw new AssertionError("no AuthHookApplicator instances");
    }

    /**
     * Sets the iam for tests.
     *
     * @param impl IamPluginAuth value
     */
    public static void setIamForTests(IamPluginAuth impl) {
        iam = impl == null ? new IamPluginAuth() : impl;
    }

    /**
     * Sets the oauth for tests.
     *
     * @param impl OauthMcpAuth value
     */
    public static void setOauthForTests(OauthMcpAuth impl) {
        oauth = impl == null ? new OauthMcpAuth() : impl;
    }

    /**
     * reset defaults.
     */
    public static void resetDefaults() {
        iam = new IamPluginAuth();
        oauth = new OauthMcpAuth();
    }

    /**
     * If IR declares {@code hook_function.plugin_auth}, run {@link IamPluginAuth}.
     *
     * <p>Strict variant (errIgnore {@code false}) — a hook failure propagates.
     *
     * @param configs node configs
     * @param headers mutable headers
     * @param query mutable query (may be null → allocated)
     * @param componentId node id
     * @return query map (possibly newly allocated)
     */
    public static Map<String, String> applyPluginAuthIfNeeded(
            Map<String, Object> configs,
            Map<String, String> headers,
            Map<String, String> query,
            String componentId) {
        return applyPluginAuthIfNeeded(configs, headers, query, componentId, false);
    }

    /**
     * If IR declares {@code hook_function.plugin_auth}, run {@link IamPluginAuth}.
     *
     * @param configs node configs
     * @param headers mutable headers
     * @param query mutable query (may be null → allocated)
     * @param componentId node id
     * @param errIgnore IR {@code exceptionEnable}: true degrades a hook failure to an unauthenticated
     *     request (oracle parity), false lets {@link AuthHookException} propagate
     * @return query map (possibly newly allocated)
     */
    @SuppressWarnings("unchecked")
    public static Map<String, String> applyPluginAuthIfNeeded(
            Map<String, Object> configs,
            Map<String, String> headers,
            Map<String, String> query,
            String componentId,
            boolean errIgnore) {
        if (!HookFunctionPaths.hasPluginAuth(configs)) {
            return query == null ? new LinkedHashMap<>() : query;
        }
        Map<String, String> hdrs = headers == null ? new LinkedHashMap<>() : headers;
        Map<String, String> q = query == null ? new LinkedHashMap<>() : query;
        Map<String, Object> auth = mapOf(configs == null ? null : configs.get("auth"));
        try {
            iam.apply(
                    auth,
                    new IamPluginAuth.ApplyContext(
                            hdrs,
                            q,
                            componentId,
                            AuthCredentialsSource.resolveIam(),
                            HookFunctionPaths.pluginAuthPath(configs)));
        } catch (AuthHookException e) {
            degradeOrRethrow(e, errIgnore, HookFunctionPaths.ROLE_PLUGIN_AUTH);
        }
        return q;
    }

    /**
     * If IR declares {@code hook_function.mcp_auth}, run {@link OauthMcpAuth}.
     *
     * <p>Strict variant (errIgnore {@code false}) — a hook failure propagates.
     *
     * @param configs node configs
     * @param headers mutable headers
     * @param query mutable query (may be null → allocated)
     * @param componentId node id / MCP name
     * @return query map (possibly newly allocated)
     */
    public static Map<String, String> applyMcpAuthIfNeeded(
            Map<String, Object> configs,
            Map<String, String> headers,
            Map<String, String> query,
            String componentId) {
        return applyMcpAuthIfNeeded(configs, headers, query, componentId, false);
    }

    /**
     * If IR declares {@code hook_function.mcp_auth}, run {@link OauthMcpAuth}.
     *
     * @param configs node configs
     * @param headers mutable headers
     * @param query mutable query (may be null → allocated)
     * @param componentId node id / MCP name
     * @param errIgnore IR {@code exceptionEnable}: true degrades a hook failure to an unauthenticated
     *     request (oracle parity), false lets {@link AuthHookException} propagate
     * @return query map (possibly newly allocated)
     */
    public static Map<String, String> applyMcpAuthIfNeeded(
            Map<String, Object> configs,
            Map<String, String> headers,
            Map<String, String> query,
            String componentId,
            boolean errIgnore) {
        if (!HookFunctionPaths.hasMcpAuth(configs)) {
            return query == null ? new LinkedHashMap<>() : query;
        }
        Map<String, String> hdrs = headers == null ? new LinkedHashMap<>() : headers;
        Map<String, String> q = query == null ? new LinkedHashMap<>() : query;
        Map<String, Object> auth = mapOf(configs == null ? null : configs.get("auth"));
        try {
            oauth.apply(
                    auth,
                    new OauthMcpAuth.ApplyContext(
                            hdrs,
                            q,
                            componentId,
                            AuthCredentialsSource.resolveOauth(),
                            HookFunctionPaths.mcpAuthPath(configs)));
        } catch (AuthHookException e) {
            degradeOrRethrow(e, errIgnore, HookFunctionPaths.ROLE_MCP_AUTH);
        }
        return q;
    }

    /**
     * Oracle parity for a failed hook: Python logs the error and continues without the auth header.
     *
     * <p>Tolerated failures are observable at WARN (cause + {@code STUDIO_DSL_IAM_*} / OAUTH hint is
     * carried by the {@link AuthHookException} message); headers already assembled are kept as-is and
     * the request proceeds unauthenticated.
     *
     * @param failure hook failure
     * @param errIgnore IR {@code exceptionEnable}
     * @param role hook role ({@code plugin_auth} / {@code mcp_auth})
     */
    private static void degradeOrRethrow(AuthHookException failure, boolean errIgnore, String role) {
        if (!errIgnore) {
            throw failure;
        }
        LOG.warning(() -> role + " hook failed; continuing without auth header (exceptionEnable=true): "
                + failure.getMessage());
    }

    /**
     * map of.
     *
     * @param o Object value
     * @return Object> result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }
}
