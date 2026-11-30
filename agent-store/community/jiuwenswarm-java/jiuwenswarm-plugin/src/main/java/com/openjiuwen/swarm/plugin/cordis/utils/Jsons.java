package com.openjiuwen.swarm.plugin.cordis.utils;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * cosmokit / Node {@code JSON.parse/stringify} — backed by Jackson.
 * Used for config deep-equal diffing and YAML/JSON loading.
 */
public final class Jsons {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private Jsons() {
    }

    public static ObjectMapper mapper() {
        return MAPPER;
    }

    /**
     * {@code JSON.stringify(value)} — pretty off, single line.
     */
    public static String stringify(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            throw new RuntimeException("Jsons.stringify failed", e);
        }
    }

    /**
     * {@code JSON.stringify(value, null, 2)} — pretty on, 2-space indent.
     */
    public static String pretty(Object value) {
        try {
            return MAPPER.copy()
                    .enable(SerializationFeature.INDENT_OUTPUT)
                    .writeValueAsString(value);
        } catch (Exception e) {
            throw new RuntimeException("Jsons.pretty failed", e);
        }
    }

    /**
     * {@code JSON.parse(str)} — returns a Map/List/scalar.
     */
    @SuppressWarnings("unchecked")
    public static <T> T parse(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            return (T) MAPPER.readValue(json, Object.class);
        } catch (Exception e) {
            throw new RuntimeException("Jsons.parse failed: " + e.getMessage(), e);
        }
    }

    /**
     * Coerce a Jackson-parsed value into a {@link LinkedHashMap}.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (var e : m.entrySet()) {
                out.put(String.valueOf(e.getKey()), e.getValue());
            }
            return out;
        }
        return new LinkedHashMap<>();
    }
}
