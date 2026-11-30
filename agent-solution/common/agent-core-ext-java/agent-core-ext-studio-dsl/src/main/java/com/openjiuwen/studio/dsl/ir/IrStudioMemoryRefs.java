/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Python {@code ir_converter._convert_global_variable_refs} parity: rewrite Studio legacy
 * {@code ${node_start.memory.xxx}} refs to {@code ${MEMORY_VARIABLE.xxx}} so End / Branch /
 * SetVariable resolve against global state updated by Start / SetVariable / LLM write-back,
 * not stale {@code node_start} io_state.
 *
 * @since 0.1.2
 */
public final class IrStudioMemoryRefs {
    private static final String LEGACY_SUBSTR = "node_start.memory";
    private static final Pattern START_MEMORY_REF =
            Pattern.compile("\\$\\{node_start\\.memory\\.([^{}]+)}");

    private IrStudioMemoryRefs() {
        throw new AssertionError("no IrStudioMemoryRefs instances");
    }

    /**
     * In-place COW rewrite of Studio memory refs on an IR document.
     *
     * @param irData workflow IR (mutated when any descendant string is rewritten)
     */
    @SuppressWarnings("unchecked")
    public static void convertInPlace(Map<String, Object> irData) {
        if (irData == null || irData.isEmpty()) {
            return;
        }
        Object components = irData.get("components");
        if (!(components instanceof List<?> list) || list.isEmpty()) {
            return;
        }
        List<?> rewritten = convertList(list);
        if (rewritten != list) {
            irData.put("components", rewritten);
        }
    }

    /**
     * Convert a single string; fast-path when the legacy substring is absent.
     *
     * @param value raw string
     * @return original or rewritten string
     */
    public static String convertString(String value) {
        if (value == null || !value.contains(LEGACY_SUBSTR)) {
            return value;
        }
        return START_MEMORY_REF.matcher(value).replaceAll("\\${MEMORY_VARIABLE.$1}");
    }

    @SuppressWarnings("unchecked")
    private static Object convertValue(Object value) {
        if (value instanceof String s) {
            return convertString(s);
        }
        if (value instanceof Map<?, ?> m) {
            return convertMap((Map<String, Object>) m);
        }
        if (value instanceof List<?> list) {
            return convertList(list);
        }
        return value;
    }

    private static Map<String, Object> convertMap(Map<String, Object> schema) {
        Map<String, Object> neu = null;
        for (Map.Entry<String, Object> e : schema.entrySet()) {
            Object converted = convertValue(e.getValue());
            if (converted != e.getValue()) {
                if (neu == null) {
                    neu = new LinkedHashMap<>(schema);
                }
                neu.put(e.getKey(), converted);
            }
        }
        return neu == null ? schema : neu;
    }

    private static List<?> convertList(List<?> schema) {
        List<Object> neu = null;
        for (int i = 0; i < schema.size(); i++) {
            Object item = schema.get(i);
            Object converted = convertValue(item);
            if (converted != item) {
                if (neu == null) {
                    neu = new ArrayList<>(schema);
                }
                neu.set(i, converted);
            }
        }
        if (neu == null) {
            return schema;
        }
        return neu;
    }
}
