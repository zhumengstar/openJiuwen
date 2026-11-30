/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowsetvariable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Python {@code LoopSetVariable} ctor: {@code variable_mapping} + {@code operator_mapping}.
 *
 * <p>Also accepts Studio IR {@code settings} list ({@code left}/{@code right} value maps).
 *
 * @since 2026-08-26
 */
public final class FlowSetVariableConfig {
    private final Map<String, Object> variableMapping;
    private final Map<String, String> operatorMapping;

    FlowSetVariableConfig(Map<String, Object> variableMapping, Map<String, String> operatorMapping) {
        this.variableMapping = variableMapping == null ? Map.of() : Map.copyOf(variableMapping);
        this.operatorMapping = operatorMapping == null ? Map.of() : Map.copyOf(operatorMapping);
    }

    /**
     * fromNodeConfigs.
     *
     * @param configs configs
     * @return result
     * @since 0.1.0
     */

    @SuppressWarnings("unchecked")
    public static FlowSetVariableConfig fromNodeConfigs(Map<String, Object> configs) {
        Map<String, Object> c = configs == null ? Map.of() : configs;
        Map<String, String> operators = new LinkedHashMap<>();
        Object rawOps = c.getOrDefault("operatorMapping", c.get("operator_mapping"));
        if (rawOps instanceof Map<?, ?> m) {
            m.forEach((k, v) -> operators.put(String.valueOf(k), String.valueOf(v)));
        }

        Map<String, Object> mapping = new LinkedHashMap<>();
        Object settings = c.get("settings");
        if (settings instanceof List<?> list && !list.isEmpty()) {
            for (Object item : list) {
                if (!(item instanceof Map<?, ?> row)) {
                    continue;
                }
                String left = extractValue(row.get("left")).orElse(null);
                if (left == null || left.isBlank()) {
                    continue;
                }
                mapping.put(left, extractRaw(row.get("right")));
                // settings rows may key operators by left map object string — also try left value
                String op = operators.getOrDefault(String.valueOf(row.get("left")), operators.getOrDefault(left, ""));
                if (!op.isBlank()) {
                    operators.putIfAbsent(left, op);
                }
            }
        } else {
            Object rawMap = c.getOrDefault("variableMapping", c.get("variable_mapping"));
            if (rawMap instanceof Map<?, ?> m) {
                m.forEach((k, v) -> mapping.put(String.valueOf(k), v));
            }
        }
        return new FlowSetVariableConfig(mapping, operators);
    }

    public Map<String, Object> variableMapping() {
        return variableMapping;
    }

    public Map<String, String> operatorMapping() {
        return operatorMapping;
    }

    /**
     * isEmpty.
     *
     * @return result
     * @since 0.1.0
     */
    public boolean isEmpty() {
        return variableMapping.isEmpty();
    }
    private static java.util.Optional<String> extractValue(Object side) {
        if (side instanceof Map<?, ?> m) {
            Object v = m.get("value");
            if (v instanceof Map<?, ?> valueMap) {
                Optional<String> fromRef = studioRefToTemplate(valueMap);
                if (fromRef.isPresent()) {
                    return fromRef;
                }
                Object content = valueMap.get("content");
                if (content instanceof String s && !s.isBlank()) {
                    return java.util.Optional.of(s);
                }
                if (content != null && !(content instanceof Map<?, ?>)) {
                    return java.util.Optional.of(String.valueOf(content));
                }
            }
            return v == null ? java.util.Optional.empty() : java.util.Optional.of(String.valueOf(v));
        }
        return side == null ? java.util.Optional.empty() : java.util.Optional.of(String.valueOf(side));
    }

    private static Object extractRaw(Object side) {
        if (side instanceof Map<?, ?> m) {
            Object v = m.get("value");
            if (v instanceof Map<?, ?> valueMap) {
                Optional<String> fromRef = studioRefToTemplate(valueMap);
                if (fromRef.isPresent()) {
                    return fromRef.get();
                }
                Object type = valueMap.get("type");
                Object content = valueMap.get("content");
                if ("literal".equals(String.valueOf(type)) || type == null) {
                    return content != null ? content : v;
                }
                if (content != null && !(content instanceof Map<?, ?>)) {
                    return content;
                }
            }
            return v;
        }
        return side;
    }

    /**
     * Studio WorkflowField value map ({@code type=ref}, {@code content.ref_node_id/ref_var_name})
     * → {@code ${node.var}} template; {@code node_start}+{@code memory.X} → {@code MEMORY_VARIABLE.X}.
     *
     * @param valueMap Studio value object
     * @return template string when the map is a resolvable ref
     */
    static Optional<String> studioRefToTemplate(Map<?, ?> valueMap) {
        Object type = valueMap.get("type");
        if (type != null && !"ref".equalsIgnoreCase(String.valueOf(type))) {
            return Optional.empty();
        }
        Object content = valueMap.get("content");
        if (!(content instanceof Map<?, ?> cm)) {
            return Optional.empty();
        }
        Object nodeId = cm.get("ref_node_id");
        Object varName = cm.get("ref_var_name");
        if (nodeId == null || varName == null) {
            Object altNode = cm.get("refNodeId");
            if (altNode == null) {
                altNode = cm.get("nodeId");
            }
            Object altVar = cm.get("refVarName");
            if (altVar == null) {
                altVar = cm.get("varName");
            }
            nodeId = altNode;
            varName = altVar;
        }
        if (nodeId == null || varName == null) {
            return Optional.empty();
        }
        String node = String.valueOf(nodeId);
        String var = String.valueOf(varName);
        if ("node_start".equals(node) && var.startsWith("memory.")) {
            return Optional.of("${MEMORY_VARIABLE." + var.substring("memory.".length()) + "}");
        }
        return Optional.of("${" + node + "." + var + "}");
    }
}
