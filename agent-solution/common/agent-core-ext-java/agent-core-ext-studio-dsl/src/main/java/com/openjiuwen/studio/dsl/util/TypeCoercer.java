/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Studio FlowCode {@code _coerce_value} / list-schema coerce (L2 §4.3.2 + Python flow_code).
 *
 * @since 2026-08-17
 */
public final class TypeCoercer {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final TypeReference<Object> JSON_TYPE = new TypeReference<>() {};

    private TypeCoercer() {}

    /**
     * Coerce a map of values using an optional per-field schema.
     *
     * @param inputs inputs
     * @param schema schema
     * @return coerced map
     */

    @SuppressWarnings("unchecked")
    public static Map<String, Object> coerceMap(Map<String, Object> inputs, Map<String, Object> schema) {
        if (inputs == null) {
        return Map.of();
    }
        if (schema == null || schema.isEmpty()) {
            return new LinkedHashMap<>(inputs);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : inputs.entrySet()) {
            Object sch = schema.get(e.getKey());
            out.put(e.getKey(), coerce(e.getValue(), typeOf(sch), sch));
        }
        return out;
    }

    /**
     * Coerce using IR field list ({@code id}/{@code type}/optional {@code schema}).
     *
     * @param values values
     * @param fieldList field defs
     * @param inputMode when true, None→defaults for string/array/object
     * @return result
     */
    public static Map<String, Object> coerceByFieldList(
            Map<String, Object> values, List<Map<String, Object>> fieldList, boolean inputMode) {
        if (values == null) {
            return Map.of();
        }
        if (fieldList == null || fieldList.isEmpty()) {
            return new LinkedHashMap<>(values);
        }
        Map<String, String> typeMap = new LinkedHashMap<>();
        for (Map<String, Object> field : fieldList) {
            Object id = field.get("id");
            if (id == null) {
                continue;
            }
            String resolved = resolveFieldType(field);
            if (resolved != null) {
                typeMap.put(String.valueOf(id), resolved);
            }
        }
        if (typeMap.isEmpty()) {
            return new LinkedHashMap<>(values);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : values.entrySet()) {
            String t = typeMap.get(e.getKey());
            if (t != null) {
                out.put(e.getKey(), coerce(e.getValue(), t, null, inputMode));
            } else {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    static String resolveFieldType(Map<String, Object> fieldDef) {
        Object fieldType = fieldDef.get("type");
        if (fieldType == null) {
            return "";
        }
        String t = String.valueOf(fieldType);
        if ("array".equals(t)) {
            Object schema = fieldDef.get("schema");
            if (schema instanceof Map<?, ?> m) {
                Object item = m.get("type");
                if (item != null) {
                    return "array<" + item + ">";
                }
            }
        }
        return t;
    }

    private static String typeOf(Object sch) {
        if (sch instanceof Map<?, ?> m) {
            Object t = m.get("type");
            return t == null ? "" : String.valueOf(t);
        }
        return sch == null ? "" : String.valueOf(sch);
    }

    /**
     * Coerce a single value.
     *
     * @param value value
     * @param type type
     * @param schema schema
     * @return coerced value
     */
    public static Object coerce(Object value, String type, Object schema) {
        return coerce(value, type, schema, false);
    }

    /**
     * Coerce a single value with optional input-mode defaults.
     *
     * @param value value
     * @param type type
     * @param schema schema
     * @param inputMode inputMode
     * @return coerced value
     */
    public static Object coerce(Object value, String type, Object schema, boolean inputMode) {
        return coerceOptional(value, type, schema, inputMode).orElse(null);
    }

    /**
     * Python {@code bool(value)} truthiness (#406 M2).
     *
     * <p>Only {@code None}, numeric zero, the empty string and empty containers are false;
     * everything else — including {@code "false"}, {@code "0"} and non-zero numbers — is true.
     * Oracle: {@code jiuwen.plugin.models.api_utils.transform_type} boolean branch.
     *
     * @param value value
     * @return Python truthiness of {@code value}
     */
    public static boolean toBoolean(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0d;
        }
        if (value instanceof String s) {
            return !s.isEmpty();
        }
        if (value instanceof Collection<?> c) {
            return !c.isEmpty();
        }
        if (value instanceof Map<?, ?> m) {
            return !m.isEmpty();
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static Optional<Object> coerceOptional(Object value, String type, Object schema, boolean inputMode) {
        if (type == null || type.isEmpty()) {
            return Optional.ofNullable(value);
        }
        if (value == null) {
            return coerceNull(type, inputMode);
        }
        try {
            if (type.startsWith("array<") && type.endsWith(">")) {
                return coerceTypedArray(value, type);
            }
            return coerceScalar(value, type);
        } catch (NullPointerException | ClassCastException
            | IllegalStateException | IllegalArgumentException | IndexOutOfBoundsException e) {
            return Optional.ofNullable(value);
        }
    }

    private static Optional<Object> coerceNull(String type, boolean inputMode) {
        if (!inputMode) {
            return Optional.empty();
        }
        if ("string".equals(type)) {
            return Optional.of("");
        }
        if ("array".equals(type) || type.startsWith("array<")) {
            return Optional.of(List.of());
        }
        if ("object".equals(type)) {
            return Optional.of(Map.of());
        }
        return Optional.empty();
    }

    private static Optional<Object> coerceTypedArray(Object value, String type) {
        String itemType = type.substring(6, type.length() - 1).trim();
        Object listVal = value;
        if (value instanceof String s) {
            // Python: json.loads then require list; non-list parsed value returned as-is (not original str).
            Object parsed = tryParseJson(s);
            if (!(parsed instanceof List<?>)) {
                return Optional.ofNullable(parsed);
            }
            listVal = parsed;
        }
        if (!(listVal instanceof List<?> list)) {
            return Optional.ofNullable(listVal);
        }
        List<Object> out = new ArrayList<>();
        for (Object item : list) {
            out.add(coerce(item, itemType, null, false));
        }
        return Optional.of(out);
    }

    private static Optional<Object> coerceScalar(Object value, String type) {
        return switch (type) {
            case "string" -> Optional.of(String.valueOf(value));
            case "integer" -> {
                if (value instanceof Boolean b) {
                    yield Optional.of(b ? 1L : 0L);
                }
                yield Optional.of(
                        value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value)));
            }
            case "number" -> {
                if (value instanceof Boolean b) {
                    yield Optional.of(b ? 1.0d : 0.0d);
                }
                yield Optional.of(
                        value instanceof Number n
                                ? n.doubleValue()
                                : Double.parseDouble(String.valueOf(value)));
            }
            case "boolean" -> {
                if (value instanceof Boolean b) {
                    yield Optional.of(b);
                }
                if (value instanceof String s) {
                    // flow_code.py::_coerce_value keeps a string-specific rule on this path (unlike
                    // bool()): "true"/"1"/"yes" are true, every other string — including "false"
                    // and "0" — is false. Locked by test_flow_code_type_coercion.py.
                    String lower = s.toLowerCase();
                    yield Optional.of("true".equals(lower) || "1".equals(lower) || "yes".equals(lower));
                }
                yield Optional.of(toBoolean(value));
            }
            case "object" -> {
                // H13 / Python: dict as-is; str → json.loads (incl. JSON null → null); else original.
                // Use ofNullable — Optional.of(null) NPE was catching back to original "null" string.
                if (value instanceof Map<?, ?>) {
                    yield Optional.of(value);
                }
                if (value instanceof String s) {
                    yield Optional.ofNullable(tryParseJson(s));
                }
                yield Optional.of(value);
            }
            case "array" -> {
                // H13 / Python: list as-is; str → json.loads (fail → original); else original.
                if (value instanceof List<?> list) {
                    yield Optional.of(new ArrayList<>(list));
                }
                if (value instanceof String s) {
                    yield Optional.ofNullable(tryParseJson(s));
                }
                yield Optional.of(value);
            }
            default -> Optional.ofNullable(value);
        };
    }

    /**
     * Parse JSON text like Python {@code json.loads}; on failure return the original string.
     *
     * @param s raw string
     * @return parsed value or {@code s}
     */
    private static Object tryParseJson(String s) {
        String t = s.trim();
        if (t.isEmpty()) {
            return s;
        }
        try {
            return MAPPER.readValue(t, JSON_TYPE);
        } catch (JsonProcessingException e) {
            return s;
        }
    }
}
