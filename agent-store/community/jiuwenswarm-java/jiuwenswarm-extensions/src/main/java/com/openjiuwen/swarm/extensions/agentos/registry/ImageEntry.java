package com.openjiuwen.swarm.extensions.agentos.registry;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** One flat framework-version row from {@code GET /api/images}. */
public record ImageEntry(String framework, String frameworkVersion, boolean defaultImage, String imageUrl,
        String workdir, List<Map<String, Object>> mounts, Integer cpu, Integer memory, List<Object> ports,
        Map<String, Object> env, String uploadedBy, String imageModuleVersion, String createdAt,
        Map<String, Object> raw) {
    public static ImageEntry fromMap(Map<String, Object> data) {
        Map<String, Object> source = data == null ? Map.of() : new LinkedHashMap<>(data);
        List<Map<String, Object>> mounts = new ArrayList<>();
        if (source.get("mounts") instanceof List<?> values) for (Object item : values) {
            if (item instanceof Map<?, ?> map) mounts.add(stringMap(map));
        }
        List<Object> ports = source.get("ports") instanceof List<?> values ? new ArrayList<>(values) : List.of();
        return new ImageEntry(text(source, "framework"), text(source, "framework_version"),
                Boolean.TRUE.equals(source.get("is_default")), text(source, "imageurl"), text(source, "workdir"),
                List.copyOf(mounts), integer(source.get("cpu")), integer(source.get("memory")), List.copyOf(ports),
                source.get("env") instanceof Map<?, ?> map ? stringMap(map) : Map.of(),
                text(source, "uploaded_by"), text(source, "image_module_version"), text(source, "created_at"), source);
    }
    private static String text(Map<String, Object> data, String key) {
        return data.get(key) == null ? "" : String.valueOf(data.get(key)).strip();
    }
    private static Integer integer(Object value) {
        if (value == null || String.valueOf(value).isBlank()) return null;
        try { return value instanceof Number number ? number.intValue() : Integer.valueOf(String.valueOf(value)); }
        catch (NumberFormatException ignored) { return null; }
    }
    private static Map<String, Object> stringMap(Map<?, ?> raw) {
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, value) -> result.put(String.valueOf(key), value));
        return result;
    }
}
