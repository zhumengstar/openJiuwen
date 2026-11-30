/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import com.openjiuwen.swarm.server.runtime.debug_trace.DebugTraceDirectives.DirectiveResult;

/**
 * Behavioural parity tests for {@link DebugTraceDirectives}.
 */
class DebugTraceDirectivesTest {

    @Test
    @DisplayName("DEBUG_PREFIX constant equals /debug")
    void debugPrefix() {
        assertThat(DebugTraceDirectives.DEBUG_PREFIX).isEqualTo("/debug");
    }

    @Test
    @DisplayName("stripSlash: present + body when /debug is followed by text")
    void stripSlashWithBody() {
        DirectiveResult r = DebugTraceDirectives.stripSlash("/debug hello world", "/debug");
        assertThat(r.cleaned()).isEqualTo("hello world");
        assertThat(r.wasPresent()).isTrue();
    }

    @Test
    @DisplayName("stripSlash: present + empty body when /debug is bare")
    void stripSlashBare() {
        DirectiveResult r = DebugTraceDirectives.stripSlash("/debug", "/debug");
        assertThat(r.cleaned()).isEmpty();
        assertThat(r.wasPresent()).isTrue();
    }

    @Test
    @DisplayName("stripSlash: not present when prefix is a different command")
    void stripSlashOther() {
        DirectiveResult r = DebugTraceDirectives.stripSlash("/help text", "/debug");
        assertThat(r.cleaned()).isEqualTo("/help text");
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripSlash: not present when prefix has no whitespace separator")
    void stripSlashNoWhitespace() {
        DirectiveResult r = DebugTraceDirectives.stripSlash("/debugfoo x", "/debug");
        assertThat(r.cleaned()).isEqualTo("/debugfoo x");
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripSlash: tolerates leading whitespace before the prefix")
    void stripSlashLeadingWhitespace() {
        DirectiveResult r = DebugTraceDirectives.stripSlash("   /debug hi", "/debug");
        assertThat(r.cleaned()).isEqualTo("hi");
        assertThat(r.wasPresent()).isTrue();
    }

    @Test
    @DisplayName("stripDebugDirective: /debug with text → present")
    void stripDebugWithText() {
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective("/debug why is x slow?");
        assertThat(r.cleaned()).isEqualTo("why is x slow?");
        assertThat(r.wasPresent()).isTrue();
    }

    @Test
    @DisplayName("stripDebugDirective: bare /debug → NOT present (rejected)")
    void stripDebugBareRejected() {
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective("/debug");
        assertThat(r.cleaned()).isEqualTo("/debug");
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripDebugDirective: no /debug → not present, query preserved")
    void stripDebugAbsent() {
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective("hello world");
        assertThat(r.cleaned()).isEqualTo("hello world");
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripDebugDirective: tolerates leading <system-reminder> block")
    void stripDebugWithSystemReminder() {
        String query = "<system-reminder>plan mode</system-reminder>/debug diagnose";
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective(query);
        assertThat(r.cleaned()).contains("<system-reminder>plan mode</system-reminder>");
        assertThat(r.cleaned()).contains("diagnose");
        assertThat(r.wasPresent()).isTrue();
    }

    @Test
    @DisplayName("stripDebugDirective: bare /debug after <system-reminder> is still rejected")
    void stripDebugBareAfterReminder() {
        String query = "<system-reminder>plan mode</system-reminder>/debug";
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective(query);
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripDebugDirective: null query → not present")
    void stripDebugNullQuery() {
        DirectiveResult r = DebugTraceDirectives.stripDebugDirective(null);
        assertThat(r.wasPresent()).isFalse();
    }

    @Test
    @DisplayName("stripSlash: null query → not present")
    void stripSlashNullQuery() {
        DirectiveResult r = DebugTraceDirectives.stripSlash(null, "/debug");
        assertThat(r.wasPresent()).isFalse();
    }
}
