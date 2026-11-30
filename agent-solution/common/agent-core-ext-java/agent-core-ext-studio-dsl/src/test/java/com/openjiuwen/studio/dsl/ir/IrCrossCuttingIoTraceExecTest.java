/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.callback.CallbackManager;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.session.stream.StreamMode;
import com.openjiuwen.core.session.stream.TraceSchema;
import com.openjiuwen.core.session.tracer.TraceWorkflowSpan;
import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Execution-level regression for FEAT-031 §4.2: IR {@code ioLogLevel} must change whether
 * node I/O appears on the TRACE stream channel.
 *
 * @since 0.1.2
 */
class IrCrossCuttingIoTraceExecTest {
    private static final Set<String> NODE_IDS = Set.of("node_start", "node_end");

    /**
     * DEBUG requests TRACE and stream carries node spans with inputs/outputs.
     */
    @Test
    void debugLevel_streamEmitsNodeIoTraceChunks() {
        IrAssembleResult assembled = assemble("DEBUG");
        List<StreamMode> modes =
                IrCrossCuttingIoTrace.ensureTraceModes(
                        assembled.crossCutting(), List.of(StreamMode.OUTPUT));
        assertThat(modes).contains(StreamMode.OUTPUT, StreamMode.TRACE);

        List<Object> chunks =
                streamChunks(assembled.workflow(), "wf-io-debug", modes, "IOLOGCANARY");
        List<TraceWorkflowSpan> nodeSpans = nodeSpansWithIo(chunks);
        assertThat(nodeSpans)
                .as("DEBUG must emit start/end node TRACE spans with inputs or outputs")
                .isNotEmpty();
        assertThat(nodeSpans)
                .as("DEBUG TRACE I/O must carry the canary city value")
                .anyMatch(IrCrossCuttingIoTraceExecTest::spanContainsCanary);
    }

    /**
     * OFF does not request TRACE and stream has no trace-channel chunks. Core 0.1.17 made
     * {@code WorkflowChunk} a class extending {@code TraceSchema}, so every {@code OutputSchema}
     * (e.g. the unconditional {@code workflow_final} frame) is now {@code TraceSchema}-typed;
     * the trace channel is identified by excluding {@code OutputSchema}.
     */
    @Test
    void offLevel_streamEmitsNoTraceChunks() {
        IrAssembleResult assembled = assemble("OFF");
        List<StreamMode> modes =
                IrCrossCuttingIoTrace.ensureTraceModes(
                        assembled.crossCutting(), List.of(StreamMode.OUTPUT));
        assertThat(modes).containsExactly(StreamMode.OUTPUT).doesNotContain(StreamMode.TRACE);

        List<Object> chunks =
                streamChunks(assembled.workflow(), "wf-io-off", modes, "IOLOGCANARY");
        assertThat(chunks.stream()
                        .filter(TraceSchema.class::isInstance)
                        .filter(chunk -> !(chunk instanceof OutputSchema))
                        .toList())
                .as("OFF must not emit TRACE-channel chunks")
                .isEmpty();
    }

    /**
     * Assemble a minimal start→end IR with the given workflow {@code ioLogLevel}.
     *
     * @param ioLogLevel IR configs.ioLogLevel
     * @return assemble result
     */
    private static IrAssembleResult assemble(String ioLogLevel) {
        Map<String, Object> ir = echoIr(ioLogLevel);
        return StudioIrSdk.loadResult(
                ir,
                IrAssembleContext.builder()
                        .workflowId(String.valueOf(ir.get("workflowId")))
                        .build());
    }

    /**
     * Stream the workflow once and collect all chunks.
     *
     * @param workflow assembled workflow
     * @param sessionId session id / namespace
     * @param modes stream modes from {@link IrCrossCuttingIoTrace#ensureTraceModes}
     * @param city canary city input for I/O visibility checks
     * @return collected stream chunks
     */
    private static List<Object> streamChunks(
            Workflow workflow, String sessionId, List<StreamMode> modes, String city) {
        WorkflowSession session =
                new WorkflowSession(
                        sessionId, null, sessionId, InMemoryState.create(), new CallbackManager());
        List<Object> chunks = new ArrayList<>();
        workflow.stream(Map.of("query", "hello", "city", city), session, null, modes)
                .forEachRemaining(chunks::add);
        return chunks;
    }

    /**
     * Collects TRACE spans for start/end nodes that carry inputs or outputs.
     *
     * @param chunks stream chunks
     * @return matching node spans
     */
    private static List<TraceWorkflowSpan> nodeSpansWithIo(List<Object> chunks) {
        List<TraceWorkflowSpan> spans = new ArrayList<>();
        for (Object chunk : chunks) {
            if (!(chunk instanceof TraceSchema trace)) {
                continue;
            }
            if (!(trace.getPayload() instanceof TraceWorkflowSpan span)) {
                continue;
            }
            if (matchesNode(span) && (span.getInputs() != null || span.getOutputs() != null)) {
                spans.add(span);
            }
        }
        return spans;
    }

    /**
     * Whether the span is for {@code node_start} / {@code node_end}.
     *
     * @param span workflow span
     * @return true when componentId or invokeId matches a node id
     */
    private static boolean matchesNode(TraceWorkflowSpan span) {
        String componentId = span.getComponentId();
        if (componentId != null && NODE_IDS.contains(componentId)) {
            return true;
        }
        String invokeId = span.getInvokeId();
        return invokeId != null && NODE_IDS.contains(invokeId);
    }

    /**
     * Whether span inputs or outputs mention the canary city.
     *
     * @param span TRACE workflow span
     * @return true when canary appears in I/O
     */
    private static boolean spanContainsCanary(TraceWorkflowSpan span) {
        return valueContains(span.getInputs(), "IOLOGCANARY")
                || valueContains(span.getOutputs(), "IOLOGCANARY");
    }

    private static boolean valueContains(Object value, String needle) {
        return value != null && String.valueOf(value).contains(needle);
    }

    /**
     * Minimal start→end IR that echoes {@code city} without LLM.
     *
     * @param ioLogLevel workflow-level I/O log level
     * @return IR map
     */
    private static Map<String, Object> echoIr(String ioLogLevel) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-io-trace-" + ioLogLevel.toLowerCase(Locale.ROOT));
        ir.put("configs", Map.of("ioLogLevel", ioLogLevel));
        ir.put("components", List.of(startNode(), endNode()));
        ir.put("connections", List.of(edge("node_start", "node_end")));
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put(
                "configs",
                Map.of(
                        "systemFields",
                        Map.of(
                                "inputs",
                                List.of(field("query")),
                                "outputs",
                                List.of(field("query"))),
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(field("city")),
                                "outputs",
                                List.of(field("city")))));
        n.put("inputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of("city", "")));
        n.put(
                "outputs",
                Map.of("systemFields", Map.of("query", ""), "userFields", Map.of("city", "")));
        return n;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("sourceType", "ref");
        ref.put("id", "result");
        ref.put("type", "string");
        ref.put("value", "${node_start.userFields.city}");
        ref.put("required", true);
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseMode",
                        "text",
                        "responseTemplate",
                        "{{result}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of("inputs", List.of(ref), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", "${node_start.userFields.city}")));
        return n;
    }

    private static Map<String, Object> field(String id) {
        return Map.of("id", id, "type", "string", "required", true);
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }
}
