/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.gateway.routing;

import java.util.Locale;
import java.util.Map;
import java.util.ServiceLoader;

/** Resolves configured clients without making the gateway depend on implementation modules. */
public final class AgentServerClientResolver {
    private AgentServerClientResolver() {
    }

    public static AgentServerClient resolve(Map<String, Object> config) {
        String type = String.valueOf(config.getOrDefault("type", "websocket")).strip().toLowerCase(Locale.ROOT);
        if ("websocket".equals(type)) {
            // ping_interval_s is the canonical WebSocket ping interval key. The historical
            // connect_timeout_s key was misused for the same purpose; we read it as a fallback
            // for backward compatibility with existing config.yaml files. Default is 90s to
            // safely cover LLM p99 response time plus tool execution.
            double pingInterval = number(config, "ping_interval_s",
                    number(config, "connect_timeout_s", 90.0));
            // ping_timeout_s is the canonical OkHttp WebSocket ping timeout. request_timeout_s
            // is the historical fallback (used by the same misnamed key path).
            double pingTimeout = number(config, "ping_timeout_s",
                    number(config, "request_timeout_s", 600.0));
            return new WebSocketAgentServerClient(pingInterval, pingTimeout);
        }
        return ServiceLoader.load(AgentServerClientProvider.class)
                .stream()
                .map(ServiceLoader.Provider::get)
                .filter(provider -> type.equals(provider.getType().strip().toLowerCase(Locale.ROOT)))
                .findFirst()
                .map(provider -> provider.create(config))
                .orElseThrow(() -> new IllegalStateException(
                        "AgentServer client type '" + type + "' is unavailable; add its provider module to the classpath"));
    }

    private static double number(Map<String, Object> config, String key, double fallback) {
        Object value = config.get(key);
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            return Double.parseDouble(text);
        }
        return fallback;
    }
}
