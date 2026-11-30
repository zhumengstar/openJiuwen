/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Behavioural parity tests for {@link DebugStreamLogger}.
 *
 * <p>Tests focus on observable output: the dump file content is read
 * back and asserted on so the wire-form is pinned, not the internal
 * state machine.
 */
class DebugStreamLoggerTest {

    private Path dumpFile;
    private DebugStreamLogger logger;

    @BeforeEach
    void setup() throws IOException {
        Path tmpDir = Files.createTempDirectory("debug-trace-test-");
        dumpFile = tmpDir.resolve("dump-agent-test.txt");
        Files.createFile(dumpFile);
    }

    @AfterEach
    void teardown() throws IOException {
        if (logger != null) {
            logger.flush();
        }
        // Temp dir cleanup
        if (dumpFile != null && Files.exists(dumpFile)) {
            Files.deleteIfExists(dumpFile);
        }
    }

    private String readDump() throws IOException {
        return Files.readString(dumpFile, StandardCharsets.UTF_8);
    }

    private DebugTraceSettings testSettings() {
        return new DebugTraceSettings(
                "agent", true, true, false,
                true, true, true, true, true,
                2000, 8000, 4000, null,
                false, false);
    }

    @Test
    @DisplayName("startRun writes the run-start header with mode/session/request")
    void startRunHeader() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid-1", "req-1", 1, testSettings());
        logger.startRun("hello", "", "");
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("========== run start ==========");
        assertThat(dump).contains("mode=agent");
        assertThat(dump).contains("session_id=sid-1");
        assertThat(dump).contains("request_id=req-1");
        assertThat(dump).contains("round_id=1");
        assertThat(dump).contains("input=hello");
        assertThat(dump).contains("========== run end ==========");
        assertThat(dump).contains("status=ok");
    }

    @Test
    @DisplayName("feed: llm_output chunks are buffered and flushed as a single text block")
    void feedLlmOutputAccumulation() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "Hello, ")));
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "world!")));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("category=text");
        assertThat(dump).contains("Hello, world!");
    }

    @Test
    @DisplayName("feed: tool_call chunk is emitted as a discrete summary")
    void feedToolCall() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("name", "memory_add");
        toolCall.put("id", "call-1");
        toolCall.put("arguments", "{\"content\":\"hello\"}");
        logger.feed(Map.of("type", "tool_call", "payload", Map.of("tool_call", toolCall)));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("category=tool_call");
        assertThat(dump).contains("tool_name=memory_add");
        assertThat(dump).contains("tool_call_id=call-1");
        assertThat(dump).contains("arguments=");
    }

    @Test
    @DisplayName("feed: tool_result chunk is emitted as a discrete summary")
    void feedToolResult() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        Map<String, Object> toolResult = new LinkedHashMap<>();
        toolResult.put("tool_name", "memory_add");
        toolResult.put("tool_call_id", "call-1");
        toolResult.put("result", "ok");
        logger.feed(Map.of("type", "tool_result", "payload", Map.of("tool_result", toolResult)));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("category=tool_result");
        assertThat(dump).contains("tool_name=memory_add");
        assertThat(dump).contains("tool_call_id=call-1");
        assertThat(dump).contains("result: ");
    }

    @Test
    @DisplayName("feed: llm_usage chunk emits input_tokens / output_tokens / total_tokens")
    void feedLlmUsage() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("input_tokens", 100);
        meta.put("output_tokens", 50);
        meta.put("total_tokens", 150);
        logger.feed(Map.of("type", "llm_usage", "payload", Map.of("usage_metadata", meta)));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("category=context_usage");
        assertThat(dump).contains("input_tokens=100");
        assertThat(dump).contains("output_tokens=50");
        assertThat(dump).contains("total_tokens=150");
    }

    @Test
    @DisplayName("feed: tool_call with secret arguments masks the value (key-based)")
    void feedToolCallMasksSecrets() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("name", "set_creds");
        toolCall.put("id", "call-1");
        toolCall.put("arguments", "{\"api_key\":\"sk-12345\",\"name\":\"alice\"}");
        logger.feed(Map.of("type", "tool_call", "payload", Map.of("tool_call", toolCall)));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        // api_key is a secret-named field; its value must be masked
        assertThat(dump).contains("api_key");
        assertThat(dump).doesNotContain("sk-12345");
        // Non-secret name remains
        assertThat(dump).contains("alice");
    }

    @Test
    @DisplayName("feed: include_tool_args=false redacts arguments to <redacted>")
    void feedToolCallRedactsArgs() throws IOException {
        DebugTraceSettings settings = new DebugTraceSettings(
                "agent", true, true, false,
                true, true, false, true, true,
                2000, 8000, 4000, null,
                false, false);
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, settings);
        logger.startRun(null, "", "");
        Map<String, Object> toolCall = new LinkedHashMap<>();
        toolCall.put("name", "x");
        toolCall.put("id", "call-1");
        toolCall.put("arguments", "{\"foo\":\"bar\"}");
        logger.feed(Map.of("type", "tool_call", "payload", Map.of("tool_call", toolCall)));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("arguments=<redacted>");
    }

    @Test
    @DisplayName("feed: include_subagent_flow=false makes feedSubagent a no-op")
    void feedSubagentDisabled() throws IOException {
        DebugTraceSettings settings = new DebugTraceSettings(
                "agent", true, true, false,
                true, true, true, true, false,
                2000, 8000, 4000, null,
                false, false);
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, settings);
        logger.startRun(null, "", "");
        assertThat(logger.capturesSubagentFlow()).isFalse();
        logger.feedSubagent("subagent:x", Map.of("type", "llm_output",
                "payload", Map.of("content", "should not appear")));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).doesNotContain("should not appear");
    }

    @Test
    @DisplayName("feed: include_model_output=false drops llm_output")
    void feedLlmOutputDisabled() throws IOException {
        DebugTraceSettings settings = new DebugTraceSettings(
                "agent", true, true, false,
                false, true, true, true, true,
                2000, 8000, 4000, null,
                false, false);
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, settings);
        logger.startRun(null, "", "");
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "drop me")));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).doesNotContain("drop me");
    }

    @Test
    @DisplayName("beginSubagent + feedSubagent + endSubagent bracket a subagent section")
    void subagentBrackets() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.beginSubagent("subagent:explore", "find x");
        logger.feedSubagent("subagent:explore", Map.of("type", "llm_output",
                "payload", Map.of("content", "x is here")));
        logger.endSubagent("subagent:explore", "ok");
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("========== subagent start ==========");
        assertThat(dump).contains("source=subagent:explore");
        assertThat(dump).contains("prompt=find x");
        assertThat(dump).contains("x is here");
        assertThat(dump).contains("========== subagent end ==========");
    }

    @Test
    @DisplayName("endRun: error_type + error recorded when an exception is provided")
    void endRunError() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.endRun("error", new RuntimeException("boom"), null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("status=error");
        assertThat(dump).contains("error_type=RuntimeException");
        assertThat(dump).contains("error=java.lang.RuntimeException: boom");
    }

    @Test
    @DisplayName("endRun: error_type / error_message strings (no exception)")
    void endRunErrorMessage() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.endRun("error", null, "controller_failed", "controller x failed");
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("status=error");
        assertThat(dump).contains("error_type=controller_failed");
        assertThat(dump).contains("error=controller x failed");
    }

    @Test
    @DisplayName("Construction with a bad path leaves the logger in a disabled state (no exceptions)")
    void constructionFailure() {
        Path badPath = Path.of("/this/does/not/exist/and/cannot/be/created/test.txt");
        DebugStreamLogger bad = new DebugStreamLogger(badPath, "agent", "sid", "rid", null, testSettings());
        // Every public method must be a no-op
        bad.startRun("x", "", "");
        bad.feed(Map.of("type", "llm_output", "payload", Map.of("content", "x")));
        bad.endRun("ok", null, null, null);
        bad.flush();
        assertThat(bad.capturesSubagentFlow()).isFalse();
    }

    @Test
    @DisplayName("startRun: input text is truncated by generic_payload_max_chars")
    void startRunInputTruncation() throws IOException {
        DebugTraceSettings settings = new DebugTraceSettings(
                "agent", true, true, false,
                true, true, true, true, true,
                2000, 8000, 10, null,
                false, false);
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, settings);
        String longInput = "x".repeat(200);
        logger.startRun(longInput, "", "");
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("truncated, original_chars=200");
    }

    @Test
    @DisplayName("feed: dict-shaped chunk with no 'type' is emitted as 'other'")
    void feedUntypedChunk() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        Map<String, Object> untyped = new LinkedHashMap<>();
        untyped.put("note", "raw");
        logger.feed(untyped);
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        assertThat(dump).contains("category=other");
        assertThat(dump).contains("note");
    }

    @Test
    @DisplayName("answer chunk after llm_output is dropped (dedup)")
    void answerDropsAfterLlmOutput() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "abc")));
        logger.feed(Map.of("type", "answer", "payload", Map.of("output", "abc")));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        // The "abc" string should appear once (from llm_output) and the
        // answer chunk should not produce a second text block.
        int count = (dump.length() - dump.replace("abc", "").length()) / 3;
        assertThat(count).isEqualTo(1);
    }

    @Test
    @DisplayName("Per-run source isolation: a main and a subagent run don't bleed")
    void perSourceIsolation() throws IOException {
        logger = new DebugStreamLogger(dumpFile, "agent", "sid", "rid", null, testSettings());
        logger.startRun(null, "", "");
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "MAIN")));
        logger.beginSubagent("sub", "p");
        logger.feedSubagent("sub", Map.of("type", "llm_output", "payload", Map.of("content", "SUB")));
        logger.endSubagent("sub", "ok");
        logger.feed(Map.of("type", "llm_output", "payload", Map.of("content", "MAIN2")));
        logger.endRun("ok", null, null, null);
        logger.flush();
        String dump = readDump();
        // MAIN and SUB chunks should each appear in their own category=text block
        assertThat(dump).contains("source=main");
        assertThat(dump).contains("source=sub");
    }
}
