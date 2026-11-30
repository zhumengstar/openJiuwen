package com.openjiuwen.swarm.extensions.agentos.config;

import com.openjiuwen.swarm.extensions.agentos.registry.RegistryConfig;
import com.openjiuwen.swarm.extensions.agentos.runtime.AgentManager;

import java.util.LinkedHashMap;
import java.util.Map;

/** Python-compatible normalizer for {@code gateway.agentos} configuration. */
public final class AgentOsConfigLoader {
    public static final String IDLE_TIMEOUT_ENV = "SANDBOX_IDLE_TIMEOUT_SECONDS";
    private AgentOsConfigLoader() { }

    public static boolean isSelected(Map<String, Object> config) {
        return "agentos_router".equals(text(client(config), "type", "websocket").strip().toLowerCase());
    }

    public static RouterConfig load(Map<String, Object> config) {
        return load(config, System.getenv());
    }

    static RouterConfig load(Map<String, Object> config, Map<String, String> environment) {
        Map<String, Object> gateway = section(config, "gateway");
        Map<String, Object> client = section(gateway, "agent_client");
        Map<String, Object> agentos = section(gateway, "agentos");
        Map<String, Object> registry = section(agentos, "registry");
        String endpoint = required(client, "frontend_endpoint");
        String urn = required(client, "function_version_urn");
        String envIdle = environment.get(IDLE_TIMEOUT_ENV);
        double idle = envIdle != null && !envIdle.isBlank() ? Double.parseDouble(envIdle)
                : decimalHonoringZero(agentos, "sandbox_idle_timeout_seconds", 600.0);
        return new RouterConfig(endpoint, urn, integer(client, "concurrency", 1),
                decimal(client, "invoke_timeout_s", 60.0),
                new RegistryConfig(text(registry, "endpoint", ""), decimal(registry, "request_timeout_s", 10.0),
                        text(registry, "node", "")),
                text(client, "agent_namespace", "default").strip(),
                decimal(client, "agent_timeout_s", 300.0),
                decimal(agentos, "creating_timeout_seconds", 60.0),
                AgentManager.normalizeKeyFields(agentos.get("agent_key_fields")),
                text(agentos, "workspace_root", "/home/agentos/users").strip(),
                idle, decimalHonoringZero(agentos, "sandbox_idle_check_interval_seconds", 30.0),
                sshSettings(agentos.get("ssh")), sshEndpoint(config),
                text(agentos, "auth_service_url", ""), decimal(agentos, "timeout", 10.0),
                bool(agentos.get("auth_enabled"), false));
    }

    private static Map<String, Object> client(Map<String, Object> config) {
        return section(section(config, "gateway"), "agent_client");
    }
    private static SshChannelEndpoint sshEndpoint(Map<String, Object> config) {
        Map<String, Object> ssh = section(section(config, "channels"), "ssh");
        if (!bool(ssh.get("enabled"), false)) return null;
        String ip = text(ssh, "listen_host", "").strip();
        int port = integer(ssh, "listen_port", 0);
        return ip.isEmpty() || port <= 0 ? null : new SshChannelEndpoint(ip, port);
    }
    private static YuanrongSshSettings sshSettings(Object value) {
        Map<String, Object> ssh = value instanceof Map<?, ?> map ? stringMap(map) : Map.of();
        return new YuanrongSshSettings(integer(ssh, "port", 2222),
                text(ssh, "user_template", "yr:instance:{instance}").strip(),
                decimal(ssh, "connect_timeout_s", 30.0),
                text(ssh, "client_keys_dir", "/root/.ssh").strip(),
                text(ssh, "known_hosts", "").strip(),
                text(ssh, "host_fingerprint", "").strip(),
                bool(ssh.get("allow_insecure_host_key"), false),
                integer(ssh, "retry_count", 3),
                decimal(ssh, "retry_interval_s", 1.0));
    }
    private static Map<String, Object> section(Map<String, Object> source, String key) {
        return source != null && source.get(key) instanceof Map<?, ?> map ? stringMap(map) : Map.of();
    }
    private static Map<String, Object> stringMap(Map<?, ?> source) {
        Map<String, Object> result = new LinkedHashMap<>();
        source.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
    private static String required(Map<String, Object> source, String key) {
        String result = text(source, key, "").strip();
        if (result.isEmpty()) throw new IllegalArgumentException(
                "gateway.agent_client.frontend_endpoint and function_version_urn are required in agentos_router mode");
        return result;
    }
    private static String text(Map<String, Object> source, String key, String fallback) {
        Object value = source.get(key);
        return value == null || String.valueOf(value).isBlank() ? fallback : String.valueOf(value);
    }
    private static int integer(Map<String, Object> source, String key, int fallback) {
        Object value = source.get(key);
        if (value == null || String.valueOf(value).isBlank()) return fallback;
        return value instanceof Number number ? number.intValue() : Integer.parseInt(String.valueOf(value));
    }
    private static double decimal(Map<String, Object> source, String key, double fallback) {
        Object value = source.get(key);
        if (value == null || String.valueOf(value).isBlank()) return fallback;
        return value instanceof Number number ? number.doubleValue() : Double.parseDouble(String.valueOf(value));
    }
    private static double decimalHonoringZero(Map<String, Object> source, String key, double fallback) {
        return decimal(source, key, fallback);
    }
    private static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean result) return result;
        if (value == null) return fallback;
        return switch (String.valueOf(value).strip().toLowerCase()) {
            case "true", "1", "yes" -> true;
            case "false", "0", "no" -> false;
            default -> fallback;
        };
    }
}
