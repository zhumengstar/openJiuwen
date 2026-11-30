/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2025. All rights reserved.
 */
package com.openjiuwen.swarm.extensions.yuanrong;

import com.openjiuwen.swarm.common.extensions.BaseExtension;
import com.openjiuwen.swarm.common.extensions.ExtensionProvider;
import com.openjiuwen.swarm.common.extensions.ExtensionRegistry;
import com.openjiuwen.swarm.gateway.routing.AgentServerClient;
import com.openjiuwen.swarm.gateway.routing.AgentServerClientProvider;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** ServiceLoader provider for {@code gateway.agent_client.type=yuanrong}. */
public final class YuanrongExtensionProvider implements ExtensionProvider, AgentServerClientProvider {
    @Override
    public String getType() {
        return "yuanrong";
    }

    @Override
    public AgentServerClient create(Map<String, Object> config) {
        String endpoint = required(config, "frontend_endpoint");
        String urn = required(config, "function_version_urn");
        return new YuanrongFrontendAgentClient(endpoint, urn,
                integer(config, "concurrency", 1),
                decimal(config, "invoke_timeout_s", 60.0),
                decimal(config, "agent_timeout_s", 300.0),
                text(config, "agent_namespace", "default"),
                integer(config, "session_ttl_s", 900));
    }

    @Override
    public Collection<? extends BaseExtension> createExtensions(ExtensionRegistry registry) {
        Map<String, Object> clientConfig = clientConfig(registry.getConfig().config());
        String type = text(clientConfig, "type", "websocket").strip().toLowerCase(Locale.ROOT);
        if (!getType().equals(type)) {
            return List.of();
        }
        return List.of(new YuanrongAgentServerClientExtension((YuanrongFrontendAgentClient) create(clientConfig)));
    }

    private static Map<String, Object> clientConfig(Map<String, Object> config) {
        Object gateway = config.get("gateway");
        if (!(gateway instanceof Map<?, ?> gatewayMap)) return Map.of();
        Object client = gatewayMap.get("agent_client");
        if (!(client instanceof Map<?, ?> clientMap)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        clientMap.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }

    private static String required(Map<String, Object> config, String key) {
        String result = text(config, key, "").strip();
        if (result.isEmpty()) {
            throw new IllegalArgumentException("gateway.agent_client." + key + " is required in yuanrong mode");
        }
        return result;
    }

    private static String text(Map<String, Object> config, String key, String fallback) {
        Object value = config.get(key);
        return value == null ? fallback : String.valueOf(value);
    }

    private static int integer(Map<String, Object> config, String key, int fallback) {
        Object value = config.get(key);
        if (value instanceof Number number) return number.intValue();
        return value == null || String.valueOf(value).isBlank() ? fallback : Integer.parseInt(String.valueOf(value));
    }

    private static double decimal(Map<String, Object> config, String key, double fallback) {
        Object value = config.get(key);
        if (value instanceof Number number) return number.doubleValue();
        return value == null || String.valueOf(value).isBlank() ? fallback : Double.parseDouble(String.valueOf(value));
    }
}
