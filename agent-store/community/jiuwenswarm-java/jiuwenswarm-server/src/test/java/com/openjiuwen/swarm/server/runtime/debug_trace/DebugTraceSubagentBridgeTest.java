/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026. All rights reserved.
 */

package com.openjiuwen.swarm.server.runtime.debug_trace;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.openjiuwen.swarm.server.runtime.debug_trace.DebugTraceSubagentBridge.StreamChunk;
import com.openjiuwen.swarm.server.runtime.debug_trace.DebugTraceSubagentBridge.Subagent;
import com.openjiuwen.swarm.server.runtime.debug_trace.DebugTraceSubagentBridge.SubagentInvocation;
import com.openjiuwen.swarm.server.runtime.debug_trace.DebugTraceSubagentBridge.TaskToolInvoker;

/**
 * Behavioural parity tests for {@link DebugTraceSubagentBridge}.
 */
class DebugTraceSubagentBridgeTest {
    @TempDir
    Path temporaryDirectory;

    @AfterEach
    void cleanup() {
        DebugTraceContext.resetAll();
        DebugTraceSubagentBridge.resetRegistration();
    }

    private DebugStreamLogger newLogger() {
        return new DebugStreamLogger(
                temporaryDirectory.resolve("debug-bridge-test-" + System.nanoTime() + ".txt"),
                "agent", "sid", "rid", null,
                DebugTraceSettings.disabled("agent"));
    }

    @Test
    @DisplayName("buildSubSessionId: browser_agent / verification_agent get deterministic ids")
    void buildSubSessionIdDeterministic() {
        assertThat(DebugTraceSubagentBridge.buildSubSessionId("parent-1", "browser_agent"))
                .isEqualTo("parent-1_sub_browser_agent");
        assertThat(DebugTraceSubagentBridge.buildSubSessionId("parent-1", "verification_agent"))
                .isEqualTo("parent-1_sub_verification_agent");
    }

    @Test
    @DisplayName("buildSubSessionId: other types get a UUID suffix")
    void buildSubSessionIdRandom() {
        String id = DebugTraceSubagentBridge.buildSubSessionId("parent-1", "explore_agent");
        assertThat(id).startsWith("parent-1_sub_explore_agent_");
        assertThat(id).hasSize("parent-1_sub_explore_agent_".length() + 8);
    }

    @Test
    @DisplayName("buildSubSessionId: empty / null subagent_type is safe")
    void buildSubSessionIdEdgeCases() {
        assertThat(DebugTraceSubagentBridge.buildSubSessionId("p", "")).startsWith("p_sub__");
        assertThat(DebugTraceSubagentBridge.buildSubSessionId("p", null)).startsWith("p_sub__");
    }

    @Test
    @DisplayName("invokeSubagentWithTrace: no debug run → falls through to plain invoke")
    void noDebugRunFallsThrough() {
        Subagent subagent = new Subagent() {
            @Override
            public Iterable<StreamChunk> stream(Map<String, Object> inputs, Object session) {
                throw new AssertionError("stream() should not be called when no debug run is active");
            }

            @Override
            public Map<String, Object> invoke(Map<String, Object> inputs, Object session) {
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("output", "from-invoke");
                return result;
            }
        };
        Map<String, Object> result = DebugTraceSubagentBridge.invokeSubagentWithTrace(
                subagent,
                new SubagentInvocation(Map.of("query", "x", "conversation_id", "sub"), null),
                "subagent:test");
        assertThat(result.get("output")).isEqualTo("from-invoke");
    }

    @Test
    @DisplayName("invokeSubagentWithTrace: debug run active → stream() is drained, chunks fed to logger")
    void debugRunDrainsStream() {
        DebugStreamLogger logger = newLogger();
        DebugTraceContext.Token token = DebugTraceContext.setDebugTraceLogger(logger);

        Subagent subagent = new Subagent() {
            @Override
            public Iterable<StreamChunk> stream(Map<String, Object> inputs, Object session) {
                List<StreamChunk> chunks = new ArrayList<>();
                chunks.add(new StreamChunk("llm_output", Map.of("content", "hello")));
                chunks.add(new StreamChunk("answer", Map.of("output", "hello")));
                return chunks;
            }

            @Override
            public Map<String, Object> invoke(Map<String, Object> inputs, Object session) {
                throw new AssertionError("invoke() should not be called in debug mode");
            }
        };
        Map<String, Object> result = DebugTraceSubagentBridge.invokeSubagentWithTrace(
                subagent,
                new SubagentInvocation(Map.of("query", "hi", "conversation_id", "sub"), null),
                "subagent:explore_agent");
        DebugTraceContext.resetDebugTraceLogger(token);
        logger.flush();

        assertThat(result).isNotNull();
        assertThat(result.get("result_type")).isEqualTo("answer");
    }

    @Test
    @DisplayName("reduceStreamChunk: llm_output accumulates into output_parts")
    void reduceStreamChunkLlmOutput() {
        List<String> parts = new ArrayList<>();
        Map<String, Object> r = DebugTraceSubagentBridge.reduceStreamChunk(
                new StreamChunk("llm_output", Map.of("content", "abc")), parts);
        assertThat(r).isNull();
        assertThat(parts).containsExactly("abc");
    }

    @Test
    @DisplayName("reduceStreamChunk: answer returns a result dict with output/result_type")
    void reduceStreamChunkAnswer() {
        List<String> parts = new ArrayList<>();
        Map<String, Object> r = DebugTraceSubagentBridge.reduceStreamChunk(
                new StreamChunk("answer", Map.of("output", "done", "result_type", "answer")), parts);
        assertThat(r).isNotNull();
        assertThat(r.get("output")).isEqualTo("done");
        assertThat(r.get("result_type")).isEqualTo("answer");
    }

    @Test
    @DisplayName("reduceStreamChunk: answer with no output + non-string content → returns null")
    void reduceStreamChunkAnswerInvalid() {
        List<String> parts = new ArrayList<>();
        Map<String, Object> r = DebugTraceSubagentBridge.reduceStreamChunk(
                new StreamChunk("answer", Map.of("content", 123)), parts);
        assertThat(r).isNull();
    }

    @Test
    @DisplayName("reduceStreamChunk: unknown type → null")
    void reduceStreamChunkUnknownType() {
        List<String> parts = new ArrayList<>();
        Map<String, Object> r = DebugTraceSubagentBridge.reduceStreamChunk(
                new StreamChunk("tool_call", Map.of("name", "x")), parts);
        assertThat(r).isNull();
    }

    @Test
    @DisplayName("reduceStreamChunk: null payload → null")
    void reduceStreamChunkNullPayload() {
        Map<String, Object> r = DebugTraceSubagentBridge.reduceStreamChunk(
                new StreamChunk("llm_output", null), new ArrayList<>());
        assertThat(r).isNull();
    }

    @Test
    @DisplayName("StreamChunk.fromObject: Map shape with type and payload")
    void streamChunkFromMap() {
        StreamChunk sc = StreamChunk.fromObject(Map.of("type", "llm_output",
                "payload", Map.of("content", "x")));
        assertThat(sc.type()).isEqualTo("llm_output");
        assertThat(sc.payload()).containsEntry("content", "x");
    }

    @Test
    @DisplayName("StreamChunk.fromObject: null → null type, empty payload")
    void streamChunkFromNull() {
        StreamChunk sc = StreamChunk.fromObject(null);
        assertThat(sc.type()).isNull();
        assertThat(sc.payload()).isEmpty();
    }

    @Test
    @DisplayName("StreamChunk.fromObject: Map without payload uses the map itself as payload")
    void streamChunkFromMapNoPayload() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "llm_output");
        m.put("content", "x");
        StreamChunk sc = StreamChunk.fromObject(m);
        assertThat(sc.type()).isEqualTo("llm_output");
        assertThat(sc.payload()).containsEntry("content", "x");
    }

    @Test
    @DisplayName("registerTaskToolBridge: first call wins; second call is a no-op")
    void registerOnce() {
        TaskToolInvoker first = (session, inputs) -> Map.of("first", true);
        TaskToolInvoker second = (session, inputs) -> Map.of("second", true);
        assertThat(DebugTraceSubagentBridge.registerTaskToolBridge(first)).isTrue();
        assertThat(DebugTraceSubagentBridge.registerTaskToolBridge(second)).isFalse();
        assertThat(DebugTraceSubagentBridge.getRegisteredTaskToolInvoker()).isSameAs(first);
    }

    @Test
    @DisplayName("registerTaskToolBridge: null invoker is rejected")
    void registerNull() {
        assertThat(DebugTraceSubagentBridge.registerTaskToolBridge(null)).isFalse();
        assertThat(DebugTraceSubagentBridge.getRegisteredTaskToolInvoker()).isNull();
    }
}
