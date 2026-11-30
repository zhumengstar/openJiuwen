/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link DebugTraceSettings}.
 */
class DebugTraceSettingsTest {

    @Test
    @DisplayName("disabled() returns a frozen record with enabled=false, dumpEnabled=false")
    void disabled() {
        DebugTraceSettings s = DebugTraceSettings.disabled("agent");
        assertThat(s.mode()).isEqualTo("agent");
        assertThat(s.enabled()).isFalse();
        assertThat(s.dumpEnabled()).isFalse();
        assertThat(s.otelEnabled()).isFalse();
        assertThat(s.includeModelOutput()).isTrue();
        assertThat(s.includeSubagentFlow()).isTrue();
        assertThat(s.maxModelOutputChars()).isNull();
    }

    @Test
    @DisplayName("disabled() with null mode defaults to empty string")
    void disabledNullMode() {
        DebugTraceSettings s = DebugTraceSettings.disabled(null);
        assertThat(s.mode()).isEmpty();
    }

    @Test
    @DisplayName("record stores every field verbatim")
    void recordFieldAccess() {
        DebugTraceSettings s = new DebugTraceSettings(
                "code", true, true, false,
                false, true, false, true, false,
                100, 200, 300, 50,
                true, false);
        assertThat(s.mode()).isEqualTo("code");
        assertThat(s.enabled()).isTrue();
        assertThat(s.dumpEnabled()).isTrue();
        assertThat(s.otelEnabled()).isFalse();
        assertThat(s.includeModelOutput()).isFalse();
        assertThat(s.includeReasoning()).isTrue();
        assertThat(s.includeToolArgs()).isFalse();
        assertThat(s.includeToolResult()).isTrue();
        assertThat(s.includeSubagentFlow()).isFalse();
        assertThat(s.toolArgsMaxChars()).isEqualTo(100);
        assertThat(s.toolResultMaxChars()).isEqualTo(200);
        assertThat(s.genericPayloadMaxChars()).isEqualTo(300);
        assertThat(s.maxModelOutputChars()).isEqualTo(50);
        assertThat(s.redactPrompts()).isTrue();
        assertThat(s.redactCompletions()).isFalse();
    }

    @Test
    @DisplayName("resolveDebugTraceSettings: empty config + no request → all enabled defaults")
    void resolveDefaults() {
        DebugTraceSettings s = DebugTraceSettings.resolveDebugTraceSettings("agent", false);
        assertThat(s.enabled()).isFalse();
        assertThat(s.dumpEnabled()).isFalse();
        assertThat(s.includeModelOutput()).isTrue();
        assertThat(s.includeToolArgs()).isTrue();
        assertThat(s.toolArgsMaxChars())
                .isEqualTo(DebugTraceSettings.DEFAULT_TOOL_ARGS_MAX_CHARS);
        assertThat(s.toolResultMaxChars())
                .isEqualTo(DebugTraceSettings.DEFAULT_TOOL_RESULT_MAX_CHARS);
        assertThat(s.genericPayloadMaxChars())
                .isEqualTo(DebugTraceSettings.DEFAULT_GENERIC_PAYLOAD_MAX_CHARS);
        assertThat(s.maxModelOutputChars()).isNull();
    }

    @Test
    @DisplayName("resolveDebugTraceSettings: request_debug=true → enabled regardless of config")
    void resolveRequestDebug() {
        DebugTraceSettings s = DebugTraceSettings.resolveDebugTraceSettings("agent", true);
        assertThat(s.enabled()).isTrue();
        assertThat(s.dumpEnabled()).isTrue();
    }
}
