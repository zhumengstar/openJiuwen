/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.session.stream.StreamMode;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Drives {@code agent-core-java} Tracer I/O reporting from {@link IrCrossCuttingConfig}.
 *
 * <p>Core creates a {@code Tracer} only when {@link StreamMode#TRACE} is requested on the stream
 * session. Hosts should call {@link #ensureTraceModes} before {@code Runner.runAgentStreaming} /
 * {@code Workflow.stream} so IR {@code ioLogLevel} takes effect without redefining Tracer semantics.
 *
 * @since 0.1.2
 */
public final class IrCrossCuttingIoTrace {
    private static final Set<String> OFF_LEVELS =
            Set.of("OFF", "NONE", "FALSE", "0", "DISABLED", "NO", "NULL");

    private IrCrossCuttingIoTrace() {
    }

    /**
     * Whether IR declares an active I/O log level that should request TRACE.
     *
     * @param config assembled cross-cutting config; null means disabled
     * @return true when workflow or any node has a non-off {@code ioLogLevel}
     */
    public static boolean isEnabled(IrCrossCuttingConfig config) {
        if (config == null) {
            return false;
        }
        if (isActiveLevel(config.workflowIoLogLevel())) {
            return true;
        }
        for (IrCrossCuttingConfig.NodeCrossCutting node : config.nodes().values()) {
            if (node != null && isActiveLevel(node.ioLogLevel())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns stream modes that include {@link StreamMode#TRACE} when I/O logging is enabled.
     *
     * @param config assembled cross-cutting config
     * @param requested caller modes; null/empty defaults to {@link StreamMode#OUTPUT}
     * @return immutable mode list suitable for Runner / Workflow.stream
     */
    public static List<StreamMode> ensureTraceModes(
            IrCrossCuttingConfig config, List<StreamMode> requested) {
        List<StreamMode> base = baseModes(requested);
        if (!isEnabled(config) || base.contains(StreamMode.TRACE)) {
            return List.copyOf(base);
        }
        List<StreamMode> withTrace = new ArrayList<>(base.size() + 1);
        withTrace.addAll(base);
        withTrace.add(StreamMode.TRACE);
        return List.copyOf(withTrace);
    }

    /**
     * Whether a raw IR level string means "I/O logging on".
     *
     * @param level IR {@code ioLogLevel} / {@code logLevel} value
     * @return false for blank or explicit off tokens
     */
    public static boolean isActiveLevel(String level) {
        if (level == null || level.isBlank()) {
            return false;
        }
        return !OFF_LEVELS.contains(level.trim().toUpperCase(Locale.ROOT));
    }

    private static List<StreamMode> baseModes(List<StreamMode> requested) {
        if (requested == null || requested.isEmpty()) {
            return List.of(StreamMode.OUTPUT);
        }
        return requested;
    }
}
