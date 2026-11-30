package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.LinkedHashMap;
import java.util.Map;

/** AgentOS registry instance row. */
public record InstanceRecord(String serviceId, String kind, String framework, String frameworkVersion,
        String node, String address, String user, String status, String dataset, Map<String, Object> raw) {
    public static InstanceRecord fromMap(Map<String, Object> data) {
        Map<String, Object> source = data == null ? Map.of() : new LinkedHashMap<>(data);
        return new InstanceRecord(text(source, "service_id"), text(source, "kind"), text(source, "framework"),
                text(source, "framework_version"), text(source, "node"), text(source, "address"),
                text(source, "user"), text(source, "status"), text(source, "dataset"), source);
    }
    private static String text(Map<String, Object> data, String key) {
        return data.get(key) == null ? "" : String.valueOf(data.get(key)).strip();
    }
}
