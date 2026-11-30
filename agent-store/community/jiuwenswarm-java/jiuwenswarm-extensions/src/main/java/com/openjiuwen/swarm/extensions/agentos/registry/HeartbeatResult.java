package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.LinkedHashMap;
import java.util.Map;

/** Registry node heartbeat response. */
public record HeartbeatResult(String node, String state, Integer ttlSeconds, Double expiresAt,
        Map<String, Object> raw) {
    public static HeartbeatResult fromMap(Map<String, Object> data) {
        Map<String, Object> source = data == null ? Map.of() : new LinkedHashMap<>(data);
        return new HeartbeatResult(text(source, "node"), text(source, "state"),
                integer(source.get("ttl_seconds")), decimal(source.get("expires_at")), source);
    }
    private static String text(Map<String, Object> data, String key) {
        return data.get(key) == null ? "" : String.valueOf(data.get(key)).strip();
    }
    private static Integer integer(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        try { return value instanceof Number number ? number.intValue() : Integer.valueOf(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return null; }
    }
    private static Double decimal(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        try { return value instanceof Number number ? number.doubleValue() : Double.valueOf(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return null; }
    }
}
