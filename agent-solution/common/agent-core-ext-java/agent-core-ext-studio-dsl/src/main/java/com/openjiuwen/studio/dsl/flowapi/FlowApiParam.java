/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowapi;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Python {@code Param} subset used by FlowApi — includes location ({@code method}),
 * {@code default_value}, and nested {@code schema} (H7 / oracle {@code request_params}).
 *
 * @since 2026-08-26
 * @param name name
 * @param description description
 * @param type type
 * @param required required
 * @param method param location: Body / Headers / Query / Path
 * @param defaultValue IR default when present
 * @param hasDefaultValue whether IR declared a default (incl. {@code false}/{@code null})
 * @param schema nested object/array&lt;object&gt; child params (may be empty)
 */
public record FlowApiParam(
        String name,
        String description,
        String type,
        boolean required,
        String method,
        Object defaultValue,
        boolean hasDefaultValue,
        List<FlowApiParam> schema) {

    /** Python {@code ParamLocation.BODY}. */
    public static final String METHOD_BODY = "Body";

    /** Python {@code ParamLocation.HEADERS}. */
    public static final String METHOD_HEADERS = "Headers";

    /** Python {@code ParamLocation.QUERY}. */
    public static final String METHOD_QUERY = "Query";

    /** Python {@code ParamLocation.PATH}. */
    public static final String METHOD_PATH = "Path";

    /**
     * Compact canonicalization — blank method → Body; null schema → empty list.
     *
     * @param name name
     * @param description description
     * @param type type
     * @param required required
     * @param method method
     * @param defaultValue defaultValue
     * @param hasDefaultValue hasDefaultValue
     * @param schema schema
     */
    public FlowApiParam {
        name = name == null ? "" : name;
        description = description == null ? "" : description;
        type = type == null ? "" : type;
        method = method == null || method.isBlank() ? METHOD_BODY : method;
        schema = schema == null ? List.of() : List.copyOf(schema);
    }

    /**
     * Parse one IR argument / response param map (recurses into {@code schema}).
     *
     * @param p IR param dict
     * @return parsed param
     */
    public static FlowApiParam fromDict(Map<String, Object> p) {
        if (p == null || p.isEmpty()) {
            return new FlowApiParam("", "", "", false, METHOD_BODY, null, false, List.of());
        }
        Object methodRaw = p.get("method");
        String method = methodRaw == null ? METHOD_BODY : String.valueOf(methodRaw);
        boolean hasDefault = p.containsKey("default_value") || p.containsKey("defaultValue");
        Object def;
        if (p.containsKey("default_value")) {
            def = p.get("default_value");
        } else if (p.containsKey("defaultValue")) {
            def = p.get("defaultValue");
        } else {
            def = null;
        }
        return new FlowApiParam(
                str(p.get("name")),
                str(p.getOrDefault("description", "")),
                str(p.getOrDefault("type", p.getOrDefault("param_type", ""))),
                bool(p.get("required")),
                method,
                def,
                hasDefault,
                parseSchema(p.get("schema")));
    }

    /**
     * Whether this param is placed at the given location (case-sensitive oracle values).
     *
     * @param location Body / Headers / Query / Path
     * @return true when method matches
     */
    public boolean atLocation(String location) {
        return method.equals(location);
    }

    /**
     * Python {@code ValueTypeEnum.is_object} — {@code object} or {@code array<object>}.
     *
     * @return true when object-shaped
     */
    public boolean isObjectType() {
        String t = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        return "object".equals(t) || "array<object>".equals(t);
    }

    /**
     * Python {@code ValueTypeEnum.is_nested_array} — {@code array&lt;...&gt;} but not bare {@code array}.
     *
     * @return true when nested array type
     */
    public boolean isNestedArrayType() {
        String t = type == null ? "" : type.trim().toLowerCase(Locale.ROOT);
        return t.startsWith("array") && !"array".equals(t);
    }

    private static List<FlowApiParam> parseSchema(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<FlowApiParam> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof Map<?, ?> m) {
                Map<String, Object> copy = new java.util.LinkedHashMap<>();
                m.forEach((k, v) -> copy.put(String.valueOf(k), v));
                if (copy.containsKey("id") && !copy.containsKey("name")) {
                    copy.put("name", copy.get("id"));
                }
                out.add(fromDict(copy));
            }
        }
        return Collections.unmodifiableList(out);
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static boolean bool(Object o) {
        if (o instanceof Boolean b) {
            return b;
        }
        if (o == null) {
            return false;
        }
        return "true".equalsIgnoreCase(String.valueOf(o));
    }
}
