/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.exceptionrecovery;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * IR {@code configs.exceptionProcess} — parity with Python {@code ExceptionConfig} /
 * {@code ir_converter._parse_exception_config}.
 *
 * <p>H6: also binds {@code timeout} (default 7200s) and {@code retryTimes} (default 0),
 * with {@link #NO_RETRY_TYPES} zeroing retries for sub-workflow / composite nodes.
 *
 * @since 2026-09-03
 */
public final class ExceptionProcessConfig {
    /** Python {@code EXCEPTION_HANDLE_INTERRUPT}. */
    public static final String HANDLE_INTERRUPT = "interrupt";

    /** Python {@code EXCEPTION_HANDLE_DEFAULT_OUTPUTS} (compare lower-cased). */
    public static final String HANDLE_DEFAULT_OUTPUTS = "defaultoutputs";

    /** Python {@code EXCEPTION_HANDLE_ERROR_BRANCH} (compare lower-cased). */
    public static final String HANDLE_ERROR_BRANCH = "errorbranch";

    /** Python {@code DEFAULT_EXECUTION_NODE_TIMEOUT}. */
    public static final double DEFAULT_TIMEOUT_SECONDS = 7200.0;

    /** Sentinel when exceptionProcess is absent — no wall-clock timeout. */
    public static final double NO_TIMEOUT = -1.0;

    /** Python {@code _NO_EXCEPTION_TYPES}. */
    public static final Set<String> NO_EXCEPTION_TYPES =
            Set.of("jiuwen.loop", "jiuwen.exception");

    /** Python {@code _NO_ERROR_BRANCH_TYPES}. */
    public static final Set<String> NO_ERROR_BRANCH_TYPES =
            Set.of("jiuwen.message", "jiuwen.card", "jiuwen.end");

    /** Python {@code _NO_RETRY_TYPES}. */
    public static final Set<String> NO_RETRY_TYPES =
            Set.of("jiuwen.subWorkflow", "jiuwen.workflowComposite");

    private static final ExceptionProcessConfig NONE =
            new ExceptionProcessConfig(
                    false, HANDLE_INTERRUPT, Map.of(), Map.of(), "", NO_TIMEOUT, 0);

    private final boolean configured;
    private final String handleType;
    private final Map<String, Object> defaultOutputs;
    private final Map<String, Object> outputsSchema;
    private final String nodeType;
    private final double timeoutSeconds;
    private final int retryTimes;

    /**
     * Create a parsed exceptionProcess binding.
     *
     * @param configured whether exceptionProcess was present
     * @param handleType lower-cased handle type
     * @param defaultOutputs user defaultOutputs map
     * @param outputsSchema outputs schema base
     * @param nodeType canonical IR type
     * @param timeoutSeconds wall-clock timeout seconds ({@link #NO_TIMEOUT} when absent)
     * @param retryTimes configured retry count (before {@link #NO_RETRY_TYPES} clamp)
     */
    private ExceptionProcessConfig(
            boolean configured,
            String handleType,
            Map<String, Object> defaultOutputs,
            Map<String, Object> outputsSchema,
            String nodeType,
            double timeoutSeconds,
            int retryTimes) {
        this.configured = configured;
        this.handleType = handleType;
        this.defaultOutputs = defaultOutputs;
        this.outputsSchema = outputsSchema;
        this.nodeType = nodeType == null ? "" : nodeType;
        this.timeoutSeconds = timeoutSeconds;
        this.retryTimes = retryTimes;
    }

    /**
     * No exceptionProcess configured — failures propagate; no timeout / retry.
     *
     * @return empty config
     */
    public static ExceptionProcessConfig none() {
        return NONE;
    }

    /**
     * Parse from node configs map (Scheme A {@code fromConfigs}).
     *
     * @param configs node configs (may contain {@code exceptionProcess})
     * @param nodeType canonical IR type
     * @return parsed config, or {@link #none()} when absent
     */
    public static ExceptionProcessConfig parse(Map<String, Object> configs, String nodeType) {
        return parse(configs, nodeType, null);
    }

    /**
     * Parse from node configs map with the node-level outputs declaration (Python
     * {@code _parse_exception_config(node)}: {@code outputs_schema = _convert_schema(node.get("outputs"))}).
     *
     * @param configs node configs (may contain {@code exceptionProcess})
     * @param nodeType canonical IR type
     * @param nodeOutputs node-level {@code outputs} declaration (nullable)
     * @return parsed config, or {@link #none()} when absent
     */
    public static ExceptionProcessConfig parse(
            Map<String, Object> configs, String nodeType, Object nodeOutputs) {
        if (configs == null || configs.isEmpty()) {
            return none();
        }
        Object epRaw = configs.get("exceptionProcess");
        if (!(epRaw instanceof Map<?, ?> epMap) || epMap.isEmpty()) {
            return none();
        }
        Map<String, Object> ep = new LinkedHashMap<>();
        epMap.forEach((k, v) -> ep.put(String.valueOf(k), v));

        String handleType = String.valueOf(ep.getOrDefault("handleType", HANDLE_INTERRUPT))
                .toLowerCase(Locale.ROOT);
        if (!HANDLE_INTERRUPT.equals(handleType)
                && !HANDLE_DEFAULT_OUTPUTS.equals(handleType)
                && !HANDLE_ERROR_BRANCH.equals(handleType)) {
            handleType = HANDLE_INTERRUPT;
        }

        Map<String, Object> defaultOutputs = mapOf(ep.get("defaultOutputs"));
        Map<String, Object> outputsSchema = mcpType(nodeType) ? Map.of() : mapOf(nodeOutputs);

        double timeout = parseTimeout(ep.get("timeout"));
        int retries = parseRetryTimes(ep.get("retryTimes"));

        return new ExceptionProcessConfig(
                true, handleType, defaultOutputs, outputsSchema, nodeType, timeout, retries);
    }

    /**
     * Coerce IR {@code timeout} — non-number / negative → {@link #DEFAULT_TIMEOUT_SECONDS}.
     *
     * @param raw IR value
     * @return timeout seconds (&gt;= 0)
     */
    static double parseTimeout(Object raw) {
        if (raw instanceof Number n) {
            double value = n.doubleValue();
            if (value < 0) {
                return DEFAULT_TIMEOUT_SECONDS;
            }
            return value;
        }
        return DEFAULT_TIMEOUT_SECONDS;
    }

    /**
     * Coerce IR {@code retryTimes} — non-int / negative → 0 (Python {@code isinstance(..., int)}).
     *
     * @param raw IR value
     * @return retry count (&gt;= 0)
     */
    static int parseRetryTimes(Object raw) {
        if (raw instanceof Integer i) {
            return i < 0 ? 0 : i;
        }
        if (raw instanceof Long l) {
            if (l < 0L || l > Integer.MAX_VALUE) {
                return 0;
            }
            return l.intValue();
        }
        return 0;
    }

    /**
     * Python {@code _parse_exception_config}: MCP node outputs use type descriptors (e.g.
     * {@code {"type": "array"}}), which must not be used as the recovery extraction template.
     *
     * @param nodeType canonical IR type
     * @return true when the node is an MCP node
     */
    private static boolean mcpType(String nodeType) {
        if (nodeType == null) {
            return false;
        }
        String type = nodeType.trim().toLowerCase(Locale.ROOT);
        return "jiuwen.mcp".equals(type) || "jiuwen.flowmcp".equals(type);
    }

    /**
     * Coerce a map-like IR value.
     *
     * @param raw raw value
     * @return unmodifiable map (possibly empty)
     */
    private static Map<String, Object> mapOf(Object raw) {
        if (!(raw instanceof Map<?, ?> m)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        m.forEach((k, v) -> out.put(String.valueOf(k), v));
        return Collections.unmodifiableMap(out);
    }

    /**
     * Whether exceptionProcess was present on the node.
     *
     * @return true when configured
     */
    public boolean configured() {
        return configured;
    }

    /**
     * Lower-cased handle type.
     *
     * @return handle type
     */
    public String handleType() {
        return handleType;
    }

    /**
     * User defaultOutputs map.
     *
     * @return defaultOutputs
     */
    public Map<String, Object> defaultOutputs() {
        return defaultOutputs;
    }

    /**
     * Outputs schema base (may be empty).
     *
     * @return outputs schema
     */
    public Map<String, Object> outputsSchema() {
        return outputsSchema;
    }

    /**
     * Node IR type used for NO_* checks.
     *
     * @return node type
     */
    public String nodeType() {
        return nodeType;
    }

    /**
     * Wall-clock timeout seconds ({@link #NO_TIMEOUT} when exceptionProcess absent).
     *
     * @return timeout seconds
     */
    public double timeoutSeconds() {
        return timeoutSeconds;
    }

    /**
     * Configured retry count before {@link #NO_RETRY_TYPES} clamp.
     *
     * @return retry times
     */
    public int retryTimes() {
        return retryTimes;
    }

    /**
     * Whether timeout / retry should wrap {@code invoke} (Python vertex registration path).
     *
     * @return true when exceptionProcess is active for this node type
     */
    public boolean appliesTimeoutRetry() {
        return configured && !nodeDisallowsExceptionHandling();
    }

    /**
     * Effective retries after {@link #NO_RETRY_TYPES} clamp (Python ir_converter warning path).
     *
     * @return retries to apply (0 when disallowed or not configured)
     */
    public int effectiveRetryTimes() {
        if (!appliesTimeoutRetry()) {
            return 0;
        }
        if (NO_RETRY_TYPES.contains(nodeType)) {
            return 0;
        }
        return retryTimes;
    }

    /**
     * Whether this node type must not use recovery (loop / exception).
     *
     * @return true when recovery is disallowed
     */
    public boolean nodeDisallowsExceptionHandling() {
        return NO_EXCEPTION_TYPES.contains(nodeType);
    }

    /**
     * Whether this node type must not retry (subWorkflow / workflowComposite).
     *
     * @return true when retry is disallowed
     */
    public boolean nodeDisallowsRetry() {
        return NO_RETRY_TYPES.contains(nodeType);
    }

    /**
     * Whether defaultOutputs recovery applies.
     *
     * @return true when defaultOutputs mode is active
     */
    public boolean isDefaultOutputs() {
        return configured
                && !nodeDisallowsExceptionHandling()
                && HANDLE_DEFAULT_OUTPUTS.equals(handleType);
    }

    /**
     * Whether this node type must not use errorBranch (message / card / end).
     *
     * @return true when errorBranch is disallowed
     */
    public boolean nodeDisallowsErrorBranch() {
        return NO_ERROR_BRANCH_TYPES.contains(nodeType);
    }

    /**
     * Whether errorBranch recovery applies.
     *
     * @return true when errorBranch mode is active
     */
    public boolean isErrorBranch() {
        return configured
                && !nodeDisallowsExceptionHandling()
                && !nodeDisallowsErrorBranch()
                && HANDLE_ERROR_BRANCH.equals(handleType);
    }
}
