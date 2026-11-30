/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Behavioural parity tests for {@link DebugTraceContext}.
 */
class DebugTraceContextTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void cleanup() {
        DebugTraceContext.resetAll();
    }

    private DebugStreamLogger newLogger() {
        return new DebugStreamLogger(
                temporaryDirectory.resolve("debug-test-" + System.nanoTime() + ".txt"),
                "agent", "sid", "rid", null,
                DebugTraceSettings.disabled("agent"));
    }

    @Test
    @DisplayName("getDebugTraceLogger: returns null when no binding is active")
    void getReturnsNull() {
        assertThat(DebugTraceContext.getDebugTraceLogger()).isNull();
    }

    @Test
    @DisplayName("setDebugTraceLogger + resetDebugTraceLogger round-trip")
    void setAndReset() {
        DebugStreamLogger logger = newLogger();
        DebugTraceContext.Token token = DebugTraceContext.setDebugTraceLogger(logger);
        assertThat(DebugTraceContext.getDebugTraceLogger()).isSameAs(logger);
        DebugTraceContext.resetDebugTraceLogger(token);
        assertThat(DebugTraceContext.getDebugTraceLogger()).isNull();
    }

    @Test
    @DisplayName("Nested set: inner binding is restored by the matching reset")
    void nestedBinding() {
        DebugStreamLogger outer = newLogger();
        DebugStreamLogger inner = newLogger();
        DebugTraceContext.Token outerToken = DebugTraceContext.setDebugTraceLogger(outer);
        DebugTraceContext.Token innerToken = DebugTraceContext.setDebugTraceLogger(inner);
        assertThat(DebugTraceContext.getDebugTraceLogger()).isSameAs(inner);
        DebugTraceContext.resetDebugTraceLogger(innerToken);
        assertThat(DebugTraceContext.getDebugTraceLogger()).isSameAs(outer);
        DebugTraceContext.resetDebugTraceLogger(outerToken);
        assertThat(DebugTraceContext.getDebugTraceLogger()).isNull();
    }

    @Test
    @DisplayName("registerDebugTraceLogger + getDebugTraceLoggerForSession round-trip")
    void sessionRegistry() {
        DebugStreamLogger logger = newLogger();
        DebugTraceContext.registerDebugTraceLogger("sid-1", logger);
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("sid-1")).isSameAs(logger);
        DebugTraceContext.unregisterDebugTraceLogger("sid-1");
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("sid-1")).isNull();
    }

    @Test
    @DisplayName("register: empty sessionId is a no-op")
    void registerEmptySessionId() {
        DebugStreamLogger logger = newLogger();
        DebugTraceContext.registerDebugTraceLogger("", logger);
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("")).isNull();
    }

    @Test
    @DisplayName("register: null logger is a no-op")
    void registerNullLogger() {
        DebugTraceContext.registerDebugTraceLogger("sid", null);
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("sid")).isNull();
    }

    @Test
    @DisplayName("unregister: empty sessionId is a no-op")
    void unregisterEmptySessionId() {
        DebugTraceContext.unregisterDebugTraceLogger("");
        // No exception
    }

    @Test
    @DisplayName("getDebugTraceLoggerForSession: empty/null returns null")
    void sessionLookupEmpty() {
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession(null)).isNull();
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("")).isNull();
    }

    @Test
    @DisplayName("resetAll: clears both thread-local and session registry")
    void resetAll() {
        DebugStreamLogger logger = newLogger();
        DebugTraceContext.setDebugTraceLogger(logger);
        DebugTraceContext.registerDebugTraceLogger("sid", logger);
        DebugTraceContext.resetAll();
        assertThat(DebugTraceContext.getDebugTraceLogger()).isNull();
        assertThat(DebugTraceContext.getDebugTraceLoggerForSession("sid")).isNull();
    }
}
