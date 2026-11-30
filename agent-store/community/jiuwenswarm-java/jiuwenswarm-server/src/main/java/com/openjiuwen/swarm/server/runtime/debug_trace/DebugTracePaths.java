/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import com.openjiuwen.swarm.common.Paths;

import java.nio.file.Path;
import java.util.regex.Pattern;

/**
 * Debug trace directory / file resolution.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/paths.py}.
 * All paths derive from
 * {@link com.openjiuwen.swarm.common.Paths#getUserWorkspaceDir()}.
 *
 * <h2>Translation status</h2>
 * <ul>
 *   <li>{@code _safe_segment} matches the Python regex; the resulting
 *       segment can never escape its parent directory.</li>
 *   <li>Mode-prefixed dirs keep Agent and Code dumps separate
 *       ({@code .agent/traces} vs {@code .code/traces}).</li>
 * </ul>
 *
 * @since 0.2.5
 */
public final class DebugTracePaths {

    private static final Pattern UNSAFE_SEGMENT_RE = Pattern.compile("[^A-Za-z0-9_.-]+");

    private DebugTracePaths() {
    }

    /**
     * Sanitize an untrusted string into a single safe path segment.
     * Mirrors Python's {@code _safe_segment}.
     */
    public static String safeSegment(String value) {
        return safeSegment(value, "_");
    }

    /**
     * Sanitize an untrusted string into a single safe path segment,
     * with a custom fallback when the result is empty.
     */
    public static String safeSegment(String value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String normalized = UNSAFE_SEGMENT_RE.matcher(value.strip()).replaceAll("_");
        normalized = normalized.replaceAll("^[._-]+|[._-]+$", "");
        if (normalized.length() > 96) {
            normalized = normalized.substring(0, 96);
        }
        return normalized.isEmpty() ? fallback : normalized;
    }

    /**
     * Return the trace directory for {@code mode}
     * ({@code .agent/traces} or {@code .code/traces}).
     * Mirrors Python's {@code debug_trace_dir}.
     */
    public static Path debugTraceDir(String mode) {
        Path root = Paths.getUserWorkspaceDir();
        String kind = mode != null && mode.startsWith("code") ? ".code" : ".agent";
        return root.resolve(kind).resolve("traces");
    }

    /**
     * Return the per-session dump file path for {@code mode}.
     * Mirrors Python's {@code debug_trace_file}.
     */
    public static Path debugTraceFile(String mode, String sessionId) {
        String kind = mode != null && mode.startsWith("code") ? "code" : "agent";
        String safeId = safeSegment(sessionId);
        return debugTraceDir(mode).resolve("dump-" + kind + "-" + safeId + ".txt");
    }

    /**
     * Resolve the mode used to select a request's local dump path.
     * Mirrors Python's {@code resolve_debug_trace_mode}.
     */
    public static String resolveDebugTraceMode(String runtimeMode, String originalMode) {
        String requested = originalMode == null ? "" : originalMode.strip().toLowerCase();
        return "agent.plan".equals(requested) ? "agent.plan" : runtimeMode;
    }
}
