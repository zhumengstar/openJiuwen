package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.LinkedHashMap;
import java.util.Map;

/** Image launch specification returned by the registry. */
public record LaunchSpec(String framework, String frameworkVersion, Map<String, Object> runtimeSpec,
        Map<String, Object> envVars, Map<String, Object> raw) {
    public static LaunchSpec fromMap(Map<String, Object> data) {
        Map<String, Object> source = data == null ? Map.of() : new LinkedHashMap<>(data);
        return new LaunchSpec(text(source, "framework"), text(source, "framework_version"),
                map(source.get("runtime_spec")), map(source.get("env_vars")), source);
    }
    private static String text(Map<String, Object> data, String key) {
        return data.get(key) == null ? "" : String.valueOf(data.get(key)).strip();
    }
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> raw)) return Map.of();
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }
}
