/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import java.util.Map;

/**
 * Effective debug-trace settings for one run.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/config.py:DebugTraceSettings}.
 * The record is constructed by
 * {@link #resolveDebugTraceSettings(String, boolean)} from a request-level
 * {@code /debug} flag and the {@code debug_trace} config block.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>Java record replaces Python's {@code @dataclass(frozen=True)}.</li>
 *   <li>Defaults match the Python dataclass field defaults exactly.</li>
 *   <li>OTel is still off (mirrors Python's documented "third phase").</li>
 * </ul>
 *
 * @since 0.2.5
 */
public record DebugTraceSettings(
        String mode,
        boolean enabled,
        boolean dumpEnabled,
        boolean otelEnabled,
        boolean includeModelOutput,
        boolean includeReasoning,
        boolean includeToolArgs,
        boolean includeToolResult,
        boolean includeSubagentFlow,
        int toolArgsMaxChars,
        int toolResultMaxChars,
        int genericPayloadMaxChars,
        Integer maxModelOutputChars,
        boolean redactPrompts,
        boolean redactCompletions
) {

    /** Disabled fallback used when the request has no {@code /debug} flag
     *  and the {@code debug_trace} config block is absent. */
    public static DebugTraceSettings disabled(String mode) {
        return new DebugTraceSettings(
                mode == null ? "" : mode,
                false,
                false,
                false,
                true,
                true,
                true,
                true,
                true,
                DEFAULT_TOOL_ARGS_MAX_CHARS,
                DEFAULT_TOOL_RESULT_MAX_CHARS,
                DEFAULT_GENERIC_PAYLOAD_MAX_CHARS,
                null,
                false,
                false);
    }

    public static final int DEFAULT_TOOL_ARGS_MAX_CHARS = 2000;
    public static final int DEFAULT_TOOL_RESULT_MAX_CHARS = 8000;
    public static final int DEFAULT_GENERIC_PAYLOAD_MAX_CHARS = 4000;

    /**
     * Resolve effective settings for {@code mode} given the request-level
     * flag. Mirrors Python's {@code resolve_debug_trace_settings}.
     */
    public static DebugTraceSettings resolveDebugTraceSettings(String mode, boolean requestDebug) {
        Map<String, Object> cfg = loadDebugTraceConfig();
        String modeKey = modeKey(mode);
        Object modeObj = cfg.get(modeKey);
        @SuppressWarnings("unchecked")
        Map<String, Object> modeCfg = modeObj instanceof Map ? (Map<String, Object>) modeObj : Map.of();
        Object limitsObj = cfg.get("limits");
        @SuppressWarnings("unchecked")
        Map<String, Object> limits = limitsObj instanceof Map ? (Map<String, Object>) limitsObj : Map.of();
        Object redactionObj = cfg.get("redaction");
        @SuppressWarnings("unchecked")
        Map<String, Object> redaction = redactionObj instanceof Map ? (Map<String, Object>) redactionObj : Map.of();

        boolean debugEnabled = requestDebug || asBoolean(modeCfg.get("enabled"), false);
        boolean dumpEnabled = debugEnabled && asBoolean(modeCfg.get("dumpEnabled"), true) != false;
        boolean otelEnabled = debugEnabled && asBoolean(modeCfg.get("otelEnabled"), false);

        Object mmoRaw = limits.get("maxModelOutputChars");
        Integer maxModelOutputChars = null;
        if (mmoRaw != null && !mmoRaw.toString().isEmpty()) {
            try {
                maxModelOutputChars = Integer.parseInt(mmoRaw.toString());
            } catch (NumberFormatException nfe) {
                maxModelOutputChars = null;
            }
        }

        return new DebugTraceSettings(
                mode == null ? "" : mode,
                debugEnabled,
                dumpEnabled,
                otelEnabled,
                asBoolean(modeCfg.get("includeModelOutput"), true),
                asBoolean(modeCfg.get("includeReasoning"), true),
                asBoolean(modeCfg.get("includeToolArgs"), true),
                asBoolean(modeCfg.get("includeToolResult"), true),
                asBoolean(modeCfg.get("includeSubagentFlow"), true),
                asInt(limits.get("toolArgsMaxChars"), DEFAULT_TOOL_ARGS_MAX_CHARS),
                asInt(limits.get("toolResultMaxChars"), DEFAULT_TOOL_RESULT_MAX_CHARS),
                asInt(limits.get("genericPayloadMaxChars"), DEFAULT_GENERIC_PAYLOAD_MAX_CHARS),
                maxModelOutputChars,
                asBoolean(redaction.get("redactPrompts"), false),
                asBoolean(redaction.get("redactCompletions"), false));
    }

    private static String modeKey(String mode) {
        return mode != null && mode.startsWith("code") ? "code" : "agent";
    }

    private static Map<String, Object> loadDebugTraceConfig() {
        try {
            Object cfg = com.openjiuwen.swarm.common.Config.getConfig().get("debug_trace");
            if (cfg instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> map = (Map<String, Object>) cfg;
                return map;
            }
            return Map.of();
        } catch (RuntimeException ignored) {
            return Map.of();
        }
    }

    private static boolean asBoolean(Object value, boolean fallback) {
        if (value == null) {
            return fallback;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        if (value instanceof String s) {
            return Boolean.parseBoolean(s);
        }
        return fallback;
    }

    private static int asInt(Object value, int fallback) {
        if (value == null || value.toString().isEmpty()) {
            return fallback;
        }
        try {
            return Integer.parseInt(value.toString());
        } catch (NumberFormatException nfe) {
            return fallback;
        }
    }
}
