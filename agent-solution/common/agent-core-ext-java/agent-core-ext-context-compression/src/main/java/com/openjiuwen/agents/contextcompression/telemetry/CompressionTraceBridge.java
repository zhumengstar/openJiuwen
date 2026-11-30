/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.agents.contextcompression.telemetry;

import com.openjiuwen.agents.contextcompression.StructuredCompactProcessor;
import com.openjiuwen.core.context.context.ContextProcessorStateRecorder.ContextCompressionState;
import com.openjiuwen.core.runner.callback.AsyncCallbackFramework;
import com.openjiuwen.core.runner.callback.ContextEvents;

import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.api.trace.Span;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Opt-in synchronous adaptation onto the host's current span and existing exporter.
 *
 * @since 2026-10-15
 */
public final class CompressionTraceBridge {
    private static final Logger LOGGER = LoggerFactory.getLogger(CompressionTraceBridge.class);
    private static final Map<AsyncCallbackFramework, Subscription> SUBSCRIPTIONS = new IdentityHashMap<>();
    private static final Set<String> NUMBERS = Set.of("before_tokens", "after_tokens", "trigger_total_tokens",
            "compression_call_max_tokens", "summary_max_tokens", "messages_to_keep", "middle_retention",
            "global_retention", "above_trigger_tokens", "attempt_count", "llm_call_count", "dropped_groups",
            "duration_ms", "identifiers_selected", "identifiers_truncated", "identifiers_repaired");
    private static final Set<String> OUTCOMES = Set.of("LLM_COMPACTED", "DETERMINISTIC_COMPACTED", "NO_OP");
    private static final Set<String> REASONS = Set.of("SUCCESS", "MODEL_NOT_CONFIGURED", "MODEL_ERROR", "MODEL_TIMEOUT",
            "DEADLINE", "INPUT_TOO_LARGE", "SUMMARY_TOO_LARGE", "INVALID_SUMMARY", "LOW_QUALITY", "NO_DECREASE",
            "NO_COMPRESSIBLE_MIDDLE", "WINDOW_FILTERED", "UNSUPPORTED_MESSAGES", "SNAPSHOT_CHANGED", "BUSY",
            "CANCELLED", "BELOW_THRESHOLD", "SUMMARY_BUDGET_CONFLICT");

    private CompressionTraceBridge() {
    }

    /**
     * Subscribe synchronously to the framework actually wired into core's callback proxy.
     *
     * @param callbacks host callback framework; global wiring is the host's responsibility
     * @return independently closeable reference-counted installation handle
     */
    public static synchronized Handle install(AsyncCallbackFramework callbacks) {
        if (callbacks == null) {
            throw new IllegalArgumentException("callbacks are required");
        }
        Subscription subscription = SUBSCRIPTIONS.get(callbacks);
        if (subscription == null) {
            Function<Map<String, Object>, Object> listener = CompressionTraceBridge::onEvent;
            callbacks.registerSync(ContextEvents.CONTEXT_COMPRESSION_STATE, listener, 0, false,
                    "structured_compact_trace", Set.of(), List.of(), null, null, 0, 0, null, "");
            subscription = new Subscription(listener);
            SUBSCRIPTIONS.put(callbacks, subscription);
        }
        subscription.references++;
        return new Handle(callbacks);
    }

    private static Object onEvent(Map<String, Object> event) {
        // The synchronous stage isolates observer failures; no executor or background work is introduced.
        CompletableFuture.completedFuture(event).thenAccept(CompressionTraceBridge::recordEvent)
                .exceptionally(error -> {
                    LOGGER.warn("Structured compaction trace adapter failed; reason=TRACE_ADAPTER_ERROR");
                    return null;
                });
        return Boolean.TRUE;
    }

    private static void recordEvent(Map<String, Object> event) {
        Span span = Span.current();
        if (!span.isRecording()) {
            return;
        }
        Object raw = event.get("state");
        Map<?, ?> state = raw instanceof ContextCompressionState compression
                ? compression.modelDump()
                : raw instanceof Map<?, ?> map ? map : Map.of();
        if (!StructuredCompactProcessor.PROCESSOR_TYPE.equals(state.get("processor"))) {
            return;
        }
        AttributesBuilder attributes = Attributes.builder().put("processor", StructuredCompactProcessor.PROCESSOR_TYPE);
        for (String key : List.of("session_id", "context_id")) {
            if (event.get(key) instanceof String value) {
                attributes.put(key, value);
            }
        }
        if (state.get("operation_id") instanceof String id) {
            attributes.put("operation_id", id);
        }
        if (state.get("status") instanceof String status
                && Set.of("started", "completed", "failed", "noop").contains(status)) {
            attributes.put("status", status);
        }
        if (state.get("compression_usage") instanceof Map<?, ?> usage
                && usage.get("details") instanceof List<?> details) {
            addDetails(attributes, details);
        }
        span.addEvent("context.compression_state", attributes.build());
    }

    private static void addDetails(AttributesBuilder attributes, List<?> details) {
        for (Object item : details) {
            if (item instanceof Map<?, ?> detail && "structured_compact".equals(detail.get("kind"))) {
                addNumbers(attributes, detail);
                boundedText(attributes, detail, "outcome", OUTCOMES);
                boundedText(attributes, detail, "reason", REASONS);
                attributes.put("algorithm_version", "1");
            }
        }
    }

    private static void addNumbers(AttributesBuilder attributes, Map<?, ?> detail) {
        for (String key : NUMBERS) {
            Object value = detail.get(key);
            if (value instanceof Number number) {
                if (number instanceof Float || number instanceof Double) {
                    attributes.put(key, number.doubleValue());
                } else {
                    attributes.put(key, number.longValue());
                }
            }
        }
    }

    private static void boundedText(AttributesBuilder attributes, Map<?, ?> detail, String key, Set<String> allowed) {
        if (detail.get(key) instanceof String value && allowed.contains(value)) {
            attributes.put(key, value);
        }
    }

    private static final class Subscription {
        private final Function<Map<String, Object>, Object> listener;
        private int references;

        Subscription(Function<Map<String, Object>, Object> listener) {
            this.listener = listener;
        }
    }

    /**
     * Close each installation handle; the last close releases only this adapter's listener.
     *
     * @since 2026-10-15
     */
    public static final class Handle implements AutoCloseable {
        private AsyncCallbackFramework callbacks;

        private Handle(AsyncCallbackFramework callbacks) {
            this.callbacks = callbacks;
        }

        @Override
        public void close() {
            synchronized (CompressionTraceBridge.class) {
                if (callbacks == null) {
                    return;
                }
                Subscription subscription = SUBSCRIPTIONS.get(callbacks);
                if (--subscription.references == 0) {
                    callbacks.unregisterSync(ContextEvents.CONTEXT_COMPRESSION_STATE, subscription.listener);
                    SUBSCRIPTIONS.remove(callbacks);
                }
                callbacks = null;
            }
        }
    }
}
