/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.multimodal;

import com.openjiuwen.harness.tools.ToolOutput;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Type guarded projections of tool payloads used by the tool contract tests.
 *
 * <p>Every projection verifies the runtime shape before narrowing, so a payload
 * regression fails with the offending type name instead of surfacing as an
 * unchecked cast deeper inside an assertion.</p>
 *
 * @since 0.1.3
 */
public final class ToolOutputs {
    /**
     * Assertion helpers only; instantiation is not meaningful.
     */
    private ToolOutputs() {
    }

    /**
     * Narrow a value to an expected type with an explicit guard.
     *
     * @param value value to narrow
     * @param type  expected runtime type
     * @param <T>   expected type parameter
     * @return the value as the expected type
     */
    public static <T> T as(Object value, Class<T> type) {
        if (!type.isInstance(value)) {
            throw new AssertionError("expected " + type.getName() + " but was: " + typeName(value));
        }
        return type.cast(value);
    }

    /**
     * Narrow a raw tool invocation result to a tool output.
     *
     * @param result value returned by {@code invoke}
     * @return the tool output
     */
    public static ToolOutput output(Object result) {
        return as(result, ToolOutput.class);
    }

    /**
     * Project the data payload of a tool output.
     *
     * @param output tool output
     * @return the payload as a string keyed map
     */
    public static Map<String, Object> dataOf(ToolOutput output) {
        return asMap(output.getData());
    }

    /**
     * Project a value to a string keyed map.
     *
     * @param value expected map payload
     * @return a new insertion ordered map holding the same entries
     */
    public static Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> copy = new LinkedHashMap<>(map.size());
            map.forEach((key, element) -> copy.put(String.valueOf(key), element));
            return copy;
        }
        throw new AssertionError("expected a map but was: " + typeName(value));
    }

    /**
     * Project a value to a list of unknown elements.
     *
     * @param value expected list payload
     * @return a new list holding the same elements
     */
    public static List<Object> asList(Object value) {
        if (value instanceof List<?> list) {
            return new ArrayList<>(list);
        }
        throw new AssertionError("expected a list but was: " + typeName(value));
    }

    /**
     * Project a value to a list of string keyed maps.
     *
     * @param value expected list payload
     * @return a new list with every element projected by {@link #asMap}
     */
    public static List<Map<String, Object>> asMapList(Object value) {
        List<Object> elements = asList(value);
        List<Map<String, Object>> copy = new ArrayList<>(elements.size());
        for (Object element : elements) {
            copy.add(asMap(element));
        }
        return copy;
    }

    /**
     * Project a value to a list of strings.
     *
     * @param value expected list payload
     * @return a new list with every element rendered as text
     */
    public static List<String> asStringList(Object value) {
        List<Object> elements = asList(value);
        List<String> copy = new ArrayList<>(elements.size());
        for (Object element : elements) {
            copy.add(String.valueOf(element));
        }
        return copy;
    }

    /**
     * Project a value to a double.
     *
     * @param value expected number payload
     * @return the numeric value as double
     */
    public static double asDouble(Object value) {
        if (value instanceof Number number) {
            return number.doubleValue();
        }
        throw new AssertionError("expected a number but was: " + typeName(value));
    }

    /**
     * Describe the runtime type of a value for assertion failures.
     *
     * @param value inspected value
     * @return the type name, or {@code null} for a missing value
     */
    private static String typeName(Object value) {
        return value == null ? "null" : value.getClass().getName();
    }
}
