package com.openjiuwen.swarm.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Helpers for converting {@code config.yaml} MCP entries to runtime configs.
 *
 * <p>Mirrors {@code jiuwenswarm/common/mcp_config.py}.
 */
public final class McpConfig {

    private static final Logger log = LoggerFactory.getLogger(McpConfig.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    private static final Set<String> HTTP_MCP_TRANSPORTS = Set.of(
            "sse", "http", "streamable-http", "streamable_http"
    );

    /**
     * Runtime representation of an MCP server configuration.
     */
    public record McpServerConfig(
            String serverName,
            String clientType,
            String serverId,
            String serverPath,
            Map<String, Object> params,
            Map<String, String> authHeaders
    ) {
    }

    private McpConfig() {
    }

    // ────────────────────────── Entry extraction ──────────────────────────

    /**
     * Return enabled {@code mcp.servers} entries from a resolved config mapping.
     *
     * @param configBase the full config map
     * @return a list of enabled server entry maps
     */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> extractEnabledMcpServerEntries(Map<String, Object> configBase) {
        if (configBase == null) {
            return List.of();
        }
        Object mcpObj = configBase.get("mcp");
        if (!(mcpObj instanceof Map<?, ?> mcpCfg)) {
            return List.of();
        }
        Object serversObj = mcpCfg.get("servers");
        if (!(serversObj instanceof List<?> servers)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : servers) {
            if (!(item instanceof Map<?, ?> entry)) {
                continue;
            }
            Object enabledVal = entry.get("enabled");
            boolean enabled = enabledVal == null || (enabledVal instanceof Boolean b && b);
            if (!enabled) {
                continue;
            }
            result.add((Map<String, Object>) entry);
        }
        return result;
    }

    // ────────────────────────── Config building ──────────────────────────

    /**
     * Build a {@link McpServerConfig} from one {@code mcp.servers} entry.
     *
     * @param entry         one config entry under {@code mcp.servers}
     * @param serverIdScope optional scope used to derive a stable {@code server_id};
     *                      when {@code null} the default random id behavior is preserved
     * @return the built config, or {@code null} when the entry is invalid
     */
    @SuppressWarnings("unchecked")
    public static McpServerConfig buildMcpServerConfig(Map<String, Object> entry, String serverIdScope) {
        Object nameObj = entry.get("name");
        String name = nameObj == null ? "" : String.valueOf(nameObj).strip();
        if (name.isEmpty()) {
            return null;
        }
        Object transportObj = entry.get("transport");
        String transport = transportObj == null ? "" : String.valueOf(transportObj).strip().toLowerCase();
        if (!Set.of("stdio", "sse", "http", "streamable-http", "streamable_http").contains(transport)) {
            return null;
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("server_name", name);
        payload.put("client_type", transport);

        Object explicitIdObj = entry.get("server_id");
        String explicitServerId = explicitIdObj == null ? "" : String.valueOf(explicitIdObj).strip();
        if (!explicitServerId.isEmpty()) {
            payload.put("server_id", explicitServerId);
        }

        if ("stdio".equals(transport)) {
            Object commandObj = entry.get("command");
            String command = commandObj == null ? "" : String.valueOf(commandObj).strip();
            if (command.isEmpty()) {
                return null;
            }
            Map<String, Object> params = new LinkedHashMap<>();
            params.put("command", command);
            Object argsObj = entry.get("args");
            if (argsObj instanceof List<?> args) {
                params.put("args", args.stream().map(String::valueOf).toList());
            }
            Object cwdObj = entry.get("cwd");
            if (cwdObj instanceof String cwd && !cwd.strip().isEmpty()) {
                params.put("cwd", cwd.strip());
            }
            Object envObj = entry.get("env");
            if (envObj instanceof Map<?, ?> env) {
                Map<String, String> envMap = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : env.entrySet()) {
                    envMap.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
                params.put("env", envMap);
            }
            Object timeoutObj = entry.get("timeout_s");
            if (timeoutObj instanceof Number n && n.intValue() > 0) {
                params.put("timeout_s", n.intValue());
            }
            payload.put("server_path", "stdio://" + name);
            payload.put("params", params);
        } else {
            Object urlObj = entry.get("url");
            String url = urlObj == null ? "" : String.valueOf(urlObj).strip();
            if (url.isEmpty()) {
                return null;
            }
            payload.put("server_path", url);
            Map<String, Object> params = new LinkedHashMap<>();
            Object headersObj = entry.get("headers");
            if (headersObj instanceof Map<?, ?> headers) {
                Map<String, String> normalizedHeaders = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : headers.entrySet()) {
                    normalizedHeaders.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                }
                params.put("headers", normalizedHeaders);
                payload.put("auth_headers", new LinkedHashMap<>(normalizedHeaders));
            }
            Object timeoutObj = entry.get("timeout_s");
            if (timeoutObj instanceof Number n && n.intValue() > 0) {
                params.put("timeout_s", n.intValue());
            }
            if (!params.isEmpty()) {
                payload.put("params", params);
            }
        }

        if (serverIdScope != null && !payload.containsKey("server_id")) {
            payload.put("server_id", stableMcpServerId(serverIdScope, name, payload));
        }

        // Assemble the record
        String serverId = payload.containsKey("server_id") ? String.valueOf(payload.get("server_id")) : null;
        String serverPath = payload.containsKey("server_path") ? String.valueOf(payload.get("server_path")) : null;
        @SuppressWarnings("unchecked")
        Map<String, Object> params = payload.containsKey("params") ? (Map<String, Object>) payload.get("params") : Map.of();
        Map<String, String> authHeaders = payload.containsKey("auth_headers")
                ? (Map<String, String>) payload.get("auth_headers")
                : null;
        return new McpServerConfig(name, transport, serverId, serverPath, params, authHeaders);
    }

    /**
     * Build all enabled MCP server configs, skipping invalid entries.
     *
     * @param configBase    the full config map
     * @param serverIdScope optional scope for stable id derivation
     * @return a list of valid MCP server configs
     */
    public static List<McpServerConfig> buildEnabledMcpServerConfigs(Map<String, Object> configBase, String serverIdScope) {
        List<McpServerConfig> configs = new ArrayList<>();
        for (Map<String, Object> entry : extractEnabledMcpServerEntries(configBase)) {
            McpServerConfig cfg = buildMcpServerConfig(entry, serverIdScope);
            if (cfg != null) {
                configs.add(cfg);
            }
        }
        return configs;
    }

    // ────────────────────────── Preflight probing ──────────────────────────

    /**
     * Reachability + auth probe for HTTP-based MCP servers.
     *
     * <p>Uses a plain {@link HttpClient} POST (never {@code client.connect()}, which
     * enters the MCP SDK's async task group and leaks ghost tasks on 401/timeout).
     * Catches: 401/403 (auth rejected), timeout (server not responding), connect
     * error (unreachable). Non-HTTP transports report reachable (no cheap probe).
     *
     * @param cfg     the MCP server config to probe
     * @param timeout optional timeout override in seconds
     * @return a two-element array: {@code [reachable, message]}
     */
    public static Object[] preflightMcpServerReachable(McpServerConfig cfg, Double timeout) {
        String transport = cfg.clientType() == null ? "" : cfg.clientType().strip().toLowerCase();
        if (!HTTP_MCP_TRANSPORTS.contains(transport)) {
            return new Object[]{true, ""};
        }
        String url = cfg.serverPath() == null ? "" : cfg.serverPath().strip();
        if (url.isEmpty()) {
            return new Object[]{false, "invalid url: empty"};
        }

        double readT;
        Object rawTimeout = cfg.params() == null ? null : cfg.params().get("timeout_s");
        if (rawTimeout instanceof Number n && n.intValue() > 0) {
            readT = n.intValue();
        } else if (timeout != null && timeout > 0) {
            readT = timeout;
        } else {
            readT = 10.0;
        }
        Duration connectTimeout = Duration.ofMillis((long) Math.min(readT, 5.0) * 1000);
        Duration readTimeout = Duration.ofMillis((long) (readT * 1000));

        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "application/json");
        headers.put("Accept", "application/json, text/event-stream");
        if (cfg.params() != null && cfg.params().get("headers") instanceof Map<?, ?> cfgHeaders) {
            for (Map.Entry<?, ?> e : cfgHeaders.entrySet()) {
                headers.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
            }
        }
        if (cfg.authHeaders() != null) {
            headers.putAll(cfg.authHeaders());
        }

        String body = """
                {"jsonrpc":"2.0","method":"initialize","id":0,"params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"mcp","version":"0.1.0"}}}""";

        try {
            HttpClient client = HttpClient.newBuilder()
                    .connectTimeout(connectTimeout)
                    .build();
            HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(readTimeout)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
            for (Map.Entry<String, String> h : headers.entrySet()) {
                reqBuilder.header(h.getKey(), h.getValue());
            }
            HttpResponse<String> resp = client.send(reqBuilder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            int status = resp.statusCode();
            if (status == 401 || status == 403) {
                return new Object[]{false, "auth rejected (HTTP " + status + ")"};
            }
            if (status >= 400) {
                String snippet = resp.body() == null ? "" : resp.body();
                snippet = snippet.length() > 120 ? snippet.substring(0, 120) : snippet;
                snippet = snippet.replace("\n", " ");
                return new Object[]{false, "http " + status + " from server" + (snippet.isEmpty() ? "" : ": " + snippet)};
            }
            return new Object[]{true, "ok (http " + status + ")"};
        } catch (java.net.http.HttpConnectTimeoutException e) {
            return new Object[]{false, "http probe timed out after " + readT + "s (server not responding): " + e.getClass().getSimpleName()};
        } catch (java.net.ConnectException e) {
            return new Object[]{false, "unreachable: " + e.getClass().getSimpleName() + ": " + e.getMessage()};
        } catch (Exception e) {
            return new Object[]{false, "probe failed: " + e.getClass().getSimpleName() + ": " + e.getMessage()};
        }
    }

    // ────────────────────────── Stable ID derivation ──────────────────────────

    /**
     * Derive a stable server id from scope + name + payload.
     */
    static String stableMcpServerId(String scope, String name, Map<String, Object> payload) {
        // Build a stable payload excluding server_id itself
        Map<String, Object> stablePayload = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : payload.entrySet()) {
            if (!"server_id".equals(e.getKey())) {
                stablePayload.put(e.getKey(), e.getValue());
            }
        }
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("scope", scope);
        raw.put("payload", stablePayload);
        try {
            String json = mapper.writeValueAsString(raw);
            String digest = sha256Hex(json.getBytes(StandardCharsets.UTF_8)).substring(0, 16);
            String safeScope = safeIdPart(scope, "scope");
            String safeName = safeIdPart(name, "server");
            return "mcp_" + safeScope + "_" + safeName + "_" + digest;
        } catch (Exception e) {
            throw new RuntimeException("Failed to derive stable MCP server id", e);
        }
    }

    static String safeIdPart(String value, String defaultValue) {
        String normalized = Pattern.compile("[^A-Za-z0-9_]+").matcher(value).replaceAll("_");
        normalized = normalized.strip();
        // strip leading/trailing underscores
        while (normalized.startsWith("_")) {
            normalized = normalized.substring(1);
        }
        while (normalized.endsWith("_")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        normalized = normalized.toLowerCase();
        if (normalized.isEmpty()) {
            return defaultValue;
        }
        return normalized.length() > 48 ? normalized.substring(0, 48) : normalized;
    }

    private static String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : hash) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("SHA-256 not available", e);
        }
    }
}
