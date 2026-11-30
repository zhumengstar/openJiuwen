/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.a2ui.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiRuntimeFinalizer.A2uiFinalizationResult;
import com.openjiuwen.swarm.server.runtime.a2ui.runtime.A2uiRuntimeFinalizer.RepairCall;

/**
 * Behavioural parity tests for {@link A2uiRuntimeFinalizer}.
 *
 * <p>Mirrors Python's
 * {@code jiuwenswarm/server/runtime/a2ui/runtime/finalizer.py}.
 * The class is intentionally tested through its public surface;
 * internal loop state is observed via the structured
 * {@link A2uiFinalizationResult} return value.
 */
class A2uiRuntimeFinalizerTest {

    private static final String VALID_BLOCK =
            "<a2ui_message>[{\"beginRendering\":{\"root\":\"root\",\"surface\":{}}}]</a2ui_message>";

    @Test
    @DisplayName("hasA2uiProtocolMarker: true for tagged content, false for plain text")
    void hasA2uiProtocolMarkerDetection() {
        assertThat(A2uiRuntimeFinalizer.hasA2uiProtocolMarker(VALID_BLOCK)).isTrue();
        assertThat(A2uiRuntimeFinalizer.hasA2uiProtocolMarker(null)).isFalse();
        assertThat(A2uiRuntimeFinalizer.hasA2uiProtocolMarker("")).isFalse();
        assertThat(A2uiRuntimeFinalizer.hasA2uiProtocolMarker("Hello world")).isFalse();
    }

    @Test
    @DisplayName("hasA2uiProtocolMarker: true for a raw-JSON line starting with a known key")
    void hasA2uiProtocolMarkerRawJson() {
        String rawJson = "{\"beginRendering\":{\"root\":\"r\",\"surface\":{}}}";
        assertThat(A2uiRuntimeFinalizer.hasA2uiProtocolMarker(rawJson)).isTrue();
    }

    @Test
    @DisplayName("shouldFinalizeA2uiContent: only true for String input with a marker")
    void shouldFinalizeA2uiContent() {
        assertThat(A2uiRuntimeFinalizer.shouldFinalizeA2uiContent(VALID_BLOCK)).isTrue();
        assertThat(A2uiRuntimeFinalizer.shouldFinalizeA2uiContent("plain")).isFalse();
        assertThat(A2uiRuntimeFinalizer.shouldFinalizeA2uiContent(null)).isFalse();
    }

    @Test
    @DisplayName("finalizeResult: returns 'skipped' for non-A2UI content without invoking repair")
    void finalizeSkipsNonA2uiContent() {
        AtomicInteger called = new AtomicInteger();
        RepairCall repair = prompt -> {
            called.incrementAndGet();
            return "rep";
        };
        A2uiFinalizationResult result = A2uiRuntimeFinalizer.finalizeResult(
                "plain text", "q", "rid", repair).join();
        assertThat(result.status()).isEqualTo("skipped");
        assertThat(result.content()).isEqualTo("plain text");
        assertThat(called).hasValue(0);
    }

    @Test
    @DisplayName("coerceContent: extracts String, Map.content, Map.output, and toString fallback")
    void coerceContentVariants() {
        assertThat(A2uiRuntimeFinalizer.coerceContent("hi")).isEqualTo("hi");
        assertThat(A2uiRuntimeFinalizer.coerceContent(Map.of("content", "x"))).isEqualTo("x");
        assertThat(A2uiRuntimeFinalizer.coerceContent(Map.of("output", "y"))).isEqualTo("y");
        assertThat(A2uiRuntimeFinalizer.coerceContent(null)).isEmpty();
        Object bean = new Object() {
            @SuppressWarnings("unused")
            public String getContent() {
                return "bean";
            }
        };
        assertThat(A2uiRuntimeFinalizer.coerceContent(bean)).isEqualTo("bean");
        Object fallback = new Object() {
            @Override
            public String toString() {
                return "fb";
            }
        };
        assertThat(A2uiRuntimeFinalizer.coerceContent(fallback)).isEqualTo("fb");
    }

    @Test
    @DisplayName("finalizeResult: repair chain is driven by an awaitable repair callback")
    void finalizeRepairChainWithAwaitable() {
        AtomicInteger attempts = new AtomicInteger();
        RepairCall repair = prompt -> {
            attempts.incrementAndGet();
            return CompletableFuture.completedFuture(VALID_BLOCK);
        };
        A2uiFinalizationResult result = A2uiRuntimeFinalizer.finalizeResult(
                "{\"beginRendering\":oops",
                "user", "rid", repair).join();
        assertThat(attempts.get()).isGreaterThanOrEqualTo(1);
        assertThat(result.status()).isIn("valid", "repaired", "repair_failed");
    }

    @Test
    @DisplayName("finalizeResult: no repair callback → repair_failed with friendly text")
    void finalizeWithoutRepairCall() {
        A2uiFinalizationResult result = A2uiRuntimeFinalizer.finalizeResult(
                "{\"beginRendering\":oops",
                "user", "rid", null).join();
        assertThat(result.status()).isEqualTo("repair_failed");
        assertThat(result.content()).isNotBlank();
        assertThat(result.validationError()).isNotNull();
    }

    @Test
    @DisplayName("finalize: convenience returns the content field of the structured result")
    void finalizeReturnsContent() {
        String result = A2uiRuntimeFinalizer.finalize(
                "plain text", "user", "rid", null).join();
        assertThat(result).isEqualTo("plain text");
    }
}
