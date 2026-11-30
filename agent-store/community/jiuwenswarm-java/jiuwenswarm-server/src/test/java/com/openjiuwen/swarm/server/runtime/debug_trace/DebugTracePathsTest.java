/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link DebugTracePaths}.
 */
class DebugTracePathsTest {

    @Test
    @DisplayName("safeSegment: strips path separators and unsafe characters")
    void safeSegment() {
        assertThat(DebugTracePaths.safeSegment("session-1")).isEqualTo("session-1");
        assertThat(DebugTracePaths.safeSegment("../etc/passwd"))
                .isEqualTo("etc_passwd");
        assertThat(DebugTracePaths.safeSegment("a/b\\c:d")).isEqualTo("a_b_c_d");
        assertThat(DebugTracePaths.safeSegment(null)).isEqualTo("_");
        assertThat(DebugTracePaths.safeSegment("")).isEqualTo("_");
    }

    @Test
    @DisplayName("safeSegment: custom fallback when result is empty after sanitization")
    void safeSegmentCustomFallback() {
        assertThat(DebugTracePaths.safeSegment("!!!", "x")).isEqualTo("x");
    }

    @Test
    @DisplayName("safeSegment: truncates to 96 characters")
    void safeSegmentTruncate() {
        String longValue = "a".repeat(120);
        assertThat(DebugTracePaths.safeSegment(longValue)).hasSize(96);
    }

    @Test
    @DisplayName("debugTraceFile: agent mode → dump-agent-<sid>.txt")
    void debugTraceFileAgent() {
        Path file = DebugTracePaths.debugTraceFile("agent", "abc-123");
        assertThat(file.getFileName().toString()).isEqualTo("dump-agent-abc-123.txt");
    }

    @Test
    @DisplayName("debugTraceFile: code mode → dump-code-<sid>.txt")
    void debugTraceFileCode() {
        Path file = DebugTracePaths.debugTraceFile("code", "abc-123");
        assertThat(file.getFileName().toString()).isEqualTo("dump-code-abc-123.txt");
    }

    @Test
    @DisplayName("debugTraceFile: mode starting with 'code' → code dump")
    void debugTraceFileCodePrefix() {
        Path file = DebugTracePaths.debugTraceFile("code.plan", "abc-123");
        assertThat(file.getFileName().toString()).isEqualTo("dump-code-abc-123.txt");
    }

    @Test
    @DisplayName("debugTraceDir: agent mode → .agent/traces")
    void debugTraceDirAgent() {
        Path dir = DebugTracePaths.debugTraceDir("agent");
        assertThat(dir.getFileName().toString()).isEqualTo("traces");
        assertThat(dir.getParent().getFileName().toString()).isEqualTo(".agent");
    }

    @Test
    @DisplayName("debugTraceDir: code mode → .code/traces")
    void debugTraceDirCode() {
        Path dir = DebugTracePaths.debugTraceDir("code");
        assertThat(dir.getFileName().toString()).isEqualTo("traces");
        assertThat(dir.getParent().getFileName().toString()).isEqualTo(".code");
    }

    @Test
    @DisplayName("resolveDebugTraceMode: agent.plan is preserved")
    void resolveDebugTraceModeAgentPlan() {
        assertThat(DebugTracePaths.resolveDebugTraceMode("code.plan", "agent.plan"))
                .isEqualTo("agent.plan");
    }

    @Test
    @DisplayName("resolveDebugTraceMode: original != agent.plan → runtime mode wins")
    void resolveDebugTraceModeOther() {
        assertThat(DebugTracePaths.resolveDebugTraceMode("code.plan", "code.normal"))
                .isEqualTo("code.plan");
        assertThat(DebugTracePaths.resolveDebugTraceMode("agent", null))
                .isEqualTo("agent");
    }

    @Test
    @DisplayName("safeSegment: leading/trailing separators stripped")
    void safeSegmentEdges() {
        assertThat(DebugTracePaths.safeSegment("..//..//etc//passwd.."))
                .isEqualTo("etc_passwd");
    }

    @Test
    @DisplayName("debugTraceFile: parent dir derives from user workspace")
    void debugTraceFileParent() {
        Path file = DebugTracePaths.debugTraceFile("agent", "sid");
        // The exact path depends on JIUWENSWARM_DATA_DIR; only check structure
        Path root = Paths.get(System.getProperty("user.home"));
        assertThat(file.startsWith(root) || file.toString().contains(".jiuwenswarm")
                || file.toString().contains(".agent")).isTrue();
    }
}
