/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */
package com.openjiuwen.swarm.server.runtime.debug_trace;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * DebugTrace — runtime tracing facade.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/debug_trace/__init__.py}
 * (42 lines). The Java port exposes the small public surface
 * (configure / is_enabled / log_span) and delegates the actual
 * tracer implementation to a runtime-supplied supplier; the rest
 * of the Python source is mostly configuration plumbing that
 * lives in the agent-core runtime layer.</p>
 */
public class DebugTrace {

    private static final Logger LOG = LoggerFactory.getLogger(DebugTrace.class);

    public interface Tracer {
        boolean isEnabled();
        void logSpan(String name, long startNanos, Map<String, Object> attrs);
    }

    /** Default no-op tracer (the runtime injects a real one). */
    public static final Tracer NOOP = new Tracer() {
        @Override
        public boolean isEnabled() { return false; }
        @Override
        public void logSpan(String name, long startNanos, Map<String, Object> attrs) {
            // no-op
        }
    };

    private volatile Tracer tracer = NOOP;

    public void setTracer(Tracer tracer) {
        this.tracer = tracer == null ? NOOP : tracer;
    }

    public boolean isEnabled() {
        return tracer.isEnabled();
    }

    public void logSpan(String name, long startNanos) {
        logSpan(name, startNanos, Map.of());
    }

    public void logSpan(String name, long startNanos, Map<String, Object> attrs) {
        if (!tracer.isEnabled()) {
            return;
        }
        Map<String, Object> enriched = new LinkedHashMap<>(attrs);
        enriched.put("span", name);
        enriched.put("elapsed_ms",
                (System.nanoTime() - startNanos) / 1_000_000L);
        tracer.logSpan(name, startNanos, enriched);
    }

    /** Begin a span and return a small handle that records end
     *  time on close. Mirrors Python's context-manager pattern. */
    public Span begin(String name) {
        return new Span(name);
    }

    /** Tracer handle. AutoCloseable so callers can use
     *  try-with-resources. */
    public final class Span implements AutoCloseable {
        private final String name;
        private final long startNanos;
        public Span(String name) {
            this.name = name;
            this.startNanos = System.nanoTime();
        }
        public String name() { return name; }
        public long startNanos() { return startNanos; }
        @Override
        public void close() {
            logSpan(name, startNanos);
        }
    }
}
