/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.session.tracer.TraceWorkflowSpan;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Iterator;
import java.util.Locale;
import java.util.NoSuchElementException;
import java.util.Objects;

/**
 * Host-side bridge: when IR {@code ioLogLevel} is active, emit TRACE node I/O to the application
 * logger so {@code host.log} / {@code docker logs} can distinguish OFF / INFO / DEBUG and search
 * canary values. Does not change {@code agent-core-java} Tracer semantics.
 *
 * @since 0.1.2
 */
public final class StudioDslIoTraceAppLog {
    /** Logger name greppable in host.log / docker logs. */
    public static final String LOGGER_NAME = "com.openjiuwen.studio.dsl.io";

    private static final Logger LOG = LoggerFactory.getLogger(LOGGER_NAME);

    private StudioDslIoTraceAppLog() {
    }

    /**
     * Logs a TRACE chunk when I/O logging is enabled. Always uses INFO so default host root
     * level surfaces canaries for both INFO and DEBUG IR tiers.
     *
     * @param chunk raw stream chunk (typically {@link TraceSchema})
     * @param config assembled cross-cutting config
     */
    public static void emit(Object chunk, IrCrossCuttingConfig config) {
        if (!IrCrossCuttingIoTrace.isEnabled(config) || !(chunk instanceof TraceSchema trace)) {
            return;
        }
        String message = formatMessage(levelLabel(config), trace);
        if (message != null && !message.isEmpty()) {
            LOG.info(message);
        }
    }

    /**
     * Wraps a streaming iterator so each TRACE chunk is emitted to the application log.
     *
     * @param source upstream iterator from Runner / Workflow.stream
     * @param config assembled cross-cutting config
     * @return iterator that forwards chunks and logs TRACE payloads
     */
    public static Iterator<Object> loggingIterator(
            Iterator<Object> source, IrCrossCuttingConfig config) {
        Objects.requireNonNull(source, "source");
        if (!IrCrossCuttingIoTrace.isEnabled(config)) {
            return source;
        }
        return new Iterator<>() {
            @Override
            public boolean hasNext() {
                return source.hasNext();
            }

            @Override
            public Object next() {
                if (!source.hasNext()) {
                    throw new NoSuchElementException();
                }
                Object chunk = source.next();
                emit(chunk, config);
                return chunk;
            }
        };
    }

    /**
     * Formats one application-log line for a TRACE chunk (package-visible for unit tests).
     *
     * @param levelLabel normalized IR ioLogLevel (INFO / DEBUG / …)
     * @param trace TRACE schema chunk
     * @return single-line message containing inputs/outputs when present
     */
    static String formatMessage(String levelLabel, TraceSchema trace) {
        if (trace == null) {
            return "";
        }
        String level = levelLabel == null || levelLabel.isBlank() ? "INFO" : levelLabel;
        Object payload = trace.getPayload();
        if (payload instanceof TraceWorkflowSpan span) {
            return "[studio-dsl][ioLog] ioLogLevel="
                    + level
                    + " type="
                    + nullToEmpty(trace.getType())
                    + " componentId="
                    + nullToEmpty(span.getComponentId())
                    + " invokeId="
                    + nullToEmpty(span.getInvokeId())
                    + " inputs="
                    + String.valueOf(span.getInputs())
                    + " outputs="
                    + String.valueOf(span.getOutputs());
        }
        return "[studio-dsl][ioLog] ioLogLevel="
                + level
                + " type="
                + nullToEmpty(trace.getType())
                + " payload="
                + String.valueOf(payload);
    }

    /**
     * Picks the IR level label used in log lines (workflow first, else first active node).
     *
     * @param config assembled cross-cutting config
     * @return upper-cased level token
     */
    static String levelLabel(IrCrossCuttingConfig config) {
        if (config == null) {
            return "INFO";
        }
        if (IrCrossCuttingIoTrace.isActiveLevel(config.workflowIoLogLevel())) {
            return config.workflowIoLogLevel().trim().toUpperCase(Locale.ROOT);
        }
        for (IrCrossCuttingConfig.NodeCrossCutting node : config.nodes().values()) {
            if (node != null && IrCrossCuttingIoTrace.isActiveLevel(node.ioLogLevel())) {
                return node.ioLogLevel().trim().toUpperCase(Locale.ROOT);
            }
        }
        return "INFO";
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
