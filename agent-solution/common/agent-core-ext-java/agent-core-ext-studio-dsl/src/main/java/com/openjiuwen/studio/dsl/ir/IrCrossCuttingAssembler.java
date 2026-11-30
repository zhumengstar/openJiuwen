/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * Assembles {@link IrCrossCuttingConfig} from Studio IR (FEAT-031 §4 横切执行配置装配).
 *
 * @since 0.1.1
 */
public final class IrCrossCuttingAssembler {
    private static final List<String> FLAT_PYTHON_KEYS =
            List.of(
                    "language",
                    "code",
                    "timeoutMs",
                    "timeout",
                    "timeout_seconds",
                    "sandbox",
                    "dependencies",
                    "requirements",
                    "localMode",
                    "executor");

    /**
     * Creates a new IrCrossCuttingAssembler instance.
     */
    private IrCrossCuttingAssembler() {
        throw new AssertionError("no IrCrossCuttingAssembler instances");
    }

    /**
     * from ir.
     *
     * @param irData {@code Map<String, Object>} value
     * @return IrCrossCuttingConfig result
     */
    @SuppressWarnings("unchecked")
    public static IrCrossCuttingConfig fromIr(Map<String, Object> irData) {
        if (irData == null) {
            return new IrCrossCuttingConfig("", null, null, Map.of());
        }
        String workflowId = stringVal(irData.get("workflowId")).orElse(null);
        Map<String, Object> rootConfigs = mapOf(irData.get("configs"));
        Map<String, Object> metadata = mapOf(irData.get("metadata"));

        String workflowLog =
                firstNonBlank(
                                stringVal(rootConfigs.get("ioLogLevel")).orElse(null),
                                stringVal(rootConfigs.get("logLevel")).orElse(null),
                                stringVal(rootConfigs.get("log_level")).orElse(null),
                                stringVal(metadata.get("ioLogLevel")).orElse(null),
                                stringVal(metadata.get("logLevel")).orElse(null),
                                stringVal(metadata.get("log_level")).orElse(null))
                        .orElse(null);
        Boolean workflowStream =
                firstBool(
                                java.util.Arrays.asList(
                                        rootConfigs.get("stream"),
                                        rootConfigs.get("streaming"),
                                        rootConfigs.get("isStreamOut"),
                                        rootConfigs.get("is_stream_out"),
                                        metadata.get("stream"),
                                        metadata.get("isStreamOut")))
                        .orElse(null);

        Map<String, IrCrossCuttingConfig.NodeCrossCutting> nodes = collectNodeCrossCutting(irData);
        return new IrCrossCuttingConfig(workflowId, workflowLog, workflowStream, nodes);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, IrCrossCuttingConfig.NodeCrossCutting> collectNodeCrossCutting(
            Map<String, Object> irData) {
        Map<String, IrCrossCuttingConfig.NodeCrossCutting> nodes = new LinkedHashMap<>();
        Object comps = irData.get("components");
        if (comps instanceof List<?> list) {
            for (Object raw : list) {
                if (!(raw instanceof Map<?, ?> m)) {
                    continue;
                }
                Map<String, Object> node = (Map<String, Object>) m;
                String id = stringVal(node.get("id")).orElse(null);
                if (id == null || id.isBlank()) {
                    continue;
                }
                Map<String, Object> cfg = mapOf(node.get("configs"));
                String type = stringVal(node.get("type")).orElse(null);
                String log =
                        firstNonBlank(
                                        stringVal(cfg.get("ioLogLevel")).orElse(null),
                                        stringVal(cfg.get("logLevel")).orElse(null),
                                        stringVal(cfg.get("log_level")).orElse(null),
                                        stringVal(cfg.get("nodeLogLevel")).orElse(null))
                                .orElse(null);
                Boolean stream =
                        firstBool(
                                        java.util.Arrays.asList(
                                                cfg.get("stream"),
                                                cfg.get("streaming"),
                                                cfg.get("isStreamOut"),
                                                cfg.get("is_stream_out")))
                                .orElse(null);
                Map<String, Object> python = extractPython(cfg, type);
                if (log == null && stream == null && python.isEmpty()) {
                    continue;
                }
                nodes.put(id, new IrCrossCuttingConfig.NodeCrossCutting(id, log, stream, python));
            }
        }
        return nodes;
    }

    /**
     * extract python.
     *
     * @param cfg Map<String, Object> value
     * @param type String value
     * @return Object> result
     */
    private static Map<String, Object> extractPython(Map<String, Object> cfg, String type) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (cfg.isEmpty()) {
            return out;
        }
        boolean codeish = type != null
                && IrComponentFactory.normalizeType(type).contains("code");
        // Explicit nested object
        Object nested = cfg.get("python");
        if (nested instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (k != null) {
                    out.put(String.valueOf(k), v);
                }
            });
        }
        Object nestedCfg = cfg.get("pythonConfig");
        if (nestedCfg instanceof Map<?, ?> m) {
            m.forEach((k, v) -> {
                if (k != null) {
                    out.put(String.valueOf(k), v);
                }
            });
        }
        // Flat fields commonly used by Studio code nodes
        putFlatPythonFields(cfg, out);
        if (!codeish && out.isEmpty()) {
            return Map.of();
        }
        return out;
    }

    private static void putFlatPythonFields(Map<String, Object> cfg, Map<String, Object> out) {
        for (String key : FLAT_PYTHON_KEYS) {
            if (cfg.containsKey(key)) {
                out.put(key, cfg.get(key));
            }
        }
    }

    /**
     * first bool.
     *
     * @param values candidate values (null elements allowed)
     * @return Optional&lt;Boolean&gt; result
     */
    private static Optional<Boolean> firstBool(List<?> values) {
        if (values == null || values.isEmpty()) {
            return Optional.empty();
        }
        for (Object v : values) {
            Optional<Boolean> b = asBool(v);
            if (b.isPresent()) {
                return b;
            }
        }
        return Optional.empty();
    }

    /**
     * as bool.
     *
     * @param v Object value
     * @return Optional<Boolean> result
     */
    private static Optional<Boolean> asBool(Object v) {
        if (v == null) {
            return Optional.empty();
        }
        if (v instanceof Boolean b) {
            return Optional.of(b);
        }
        if (v instanceof Number n) {
            return Optional.of(n.intValue() != 0);
        }
        String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
        if (s.isEmpty()) {
            return Optional.empty();
        }
        if ("true".equals(s) || "1".equals(s) || "yes".equals(s)) {
            return Optional.of(true);
        }
        if ("false".equals(s) || "0".equals(s) || "no".equals(s)) {
            return Optional.of(false);
        }
        return Optional.empty();
    }

    /**
     * first non blank.
     *
     * @param values String... value
     * @return Optional<String> result
     */
    private static Optional<String> firstNonBlank(String... values) {
        if (values == null) {
            return Optional.empty();
        }
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return Optional.of(v.trim());
            }
        }
        return Optional.empty();
    }

    /**
     * string val.
     *
     * @param o Object value
     * @return Optional<String> result
     */
    private static Optional<String> stringVal(Object o) {
        if (o == null) {
            return Optional.empty();
        }
        String s = String.valueOf(o);
        return s.isBlank() ? Optional.empty() : Optional.of(s);
    }

    /**
     * map of.
     *
     * @param o Object value
     * @return Object> result
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object o) {
        if (o instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        return Map.of();
    }
}
