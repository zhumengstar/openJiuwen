/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowmcp;

import com.openjiuwen.core.foundation.tool.mcp.McpClient;
import com.openjiuwen.core.foundation.tool.mcp.McpServerConfig;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * MCP client wrapper — mirrors Python SSEClientNew/StreamableHttpClientNew runtime-kwargs handling:
 * pops {@link FlowMcpEngine#JIUWEN_RUNTIME_KWARGS} and merges {@code runtime_auth.headers} into
 * request auth headers before delegating to core {@link McpClient}.
 *
 * @since 2026-08-26
 */
final class RuntimeAwareMcpClient implements McpClient {
    /** Hop-by-hop / request-framing headers never accepted from caller runtime_auth. */
    private static final Set<String> DENIED_HEADERS =
            Set.of(
                    "host",
                    "content-length",
                    "transfer-encoding",
                    "connection",
                    "keep-alive",
                    "upgrade",
                    "te",
                    "trailer",
                    "proxy-authorization",
                    "proxy-authenticate");

    /** Allow Authorization, Cookie, Api-*, and X-* only (case-insensitive name match). */
    private static final Pattern ALLOWED_HEADER_NAME =
            Pattern.compile("(?i)^(Authorization|Cookie|Api-[\\w-]+|X-[\\w-]+)$");

    private final McpClient delegate;
    private final McpServerConfig config;
    private final List<McpToolParam> toolParams;

    RuntimeAwareMcpClient(McpClient delegate, McpServerConfig config, List<McpToolParam> toolParams) {
        this.delegate = delegate;
        this.config = config;
        this.toolParams = toolParams == null ? List.of() : List.copyOf(toolParams);
    }

    List<McpToolParam> toolParams() {
        return toolParams;
    }
    McpServerConfig config() {
        return config;
    }

    @Override
    public boolean connect(int retryTimes, float timeout) throws Exception {
        return delegate.connect(retryTimes, timeout);
    }

    @Override
    public boolean disconnect(float timeout) throws Exception {
        return delegate.disconnect(timeout);
    }

    @Override
    public List<Object> listTools(float timeout) throws Exception {
        return delegate.listTools(timeout);
    }

    @Override
    public Object callTool(String toolName, Map<String, Object> arguments, float timeout) throws Exception {
        Map<String, Object> args = arguments == null ? new HashMap<>() : new HashMap<>(arguments);
        Object kwargsRaw = args.remove(FlowMcpEngine.JIUWEN_RUNTIME_KWARGS);
        Map<String, String> extraHeaders = extractRuntimeHeaders(kwargsRaw);

        Map<String, String> auth = config.getAuthHeaders();
        Map<String, String> snapshot = auth == null ? Map.of() : new HashMap<>(auth);
        try {
            if (auth != null && !extraHeaders.isEmpty()) {
                auth.putAll(extraHeaders);
            }
            return delegate.callTool(toolName, args, timeout);
        } finally {
            if (auth != null) {
                auth.clear();
                auth.putAll(snapshot);
            }
        }
    }

    @Override
    public Optional<Object> getToolInfo(String toolName, float timeout) throws Exception {
        return delegate.getToolInfo(toolName, timeout);
    }

    @Override
    public String getServerPath() {
        String configured = config.getServerPath();
        return configured != null && !configured.isBlank() ? configured : delegate.getServerPath();
    }
    static Map<String, String> extractRuntimeHeaders(Object kwargsRaw) {
        Map<String, String> out = new HashMap<>();
        if (!(kwargsRaw instanceof Map<?, ?> kwargs)) {
            return out;
        }
        Object runtimeAuth = kwargs.get("runtime_auth");
        if (runtimeAuth instanceof Map<?, ?> ra) {
            Object headers = ra.get("headers");
            if (headers instanceof Map<?, ?> h) {
                h.forEach(
                        (k, v) -> {
                            String name = stripCrlf(String.valueOf(k)).trim();
                            String value = stripCrlf(v == null ? "" : String.valueOf(v));
                            if (name.isEmpty() || !isAllowedRuntimeHeader(name)) {
                                return;
                            }
                            out.put(name, value);
                        });
            }
        }
        return out;
    }

    static boolean isAllowedRuntimeHeader(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        if (DENIED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
            return false;
        }
        return ALLOWED_HEADER_NAME.matcher(name).matches();
    }

    static String stripCrlf(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        return raw.replace("\r", "").replace("\n", "");
    }
}
