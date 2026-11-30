/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * #406 M26 parity — Python {@code IRConverter} "Add missing connections based on schema
 * references" ({@code ir_converter.py:2006-2053}): a target whose node-level inputs reference
 * {@code ${node_a.x}} must depend on {@code node_a} even when the canvas only drew another
 * incoming edge. Real-world case from the oracle comment: End/Message templates reference a
 * branch node's output while the declared connections only carry the other incoming edge.
 *
 * <p>Java rule for this phase: completion is append-only — declared connections are never
 * touched. A missing {@code src -> tgt} pair completes as a stream edge when the existing
 * {@code isStreamEdge} says so, or as a batch edge ({@code addConnection}) when the target is
 * mix-mode (its schema also references a stream source — oracle
 * {@code ir_converter.py:2030-2032}) and of a stream-input-capable type (oracle
 * {@code ir_converter.py:2047-2053}). Aggregate targets are excluded (oracle
 * {@code _AGGREGATE_TYPES}: aggregate resolves {@code $ref} fields from io_state and must not
 * receive extra batch triggers), and non-mix-mode targets get no batch completion.
 *
 * @since 2026-09-28
 */
class AssemblySchemaRefEdgeTest {
    private static final String A_CANARY = "M26-A-CANARY";
    private static final String B_CANARY = "M26-B-CANARY";
    private static final String S_CANARY = "M26-S-CANARY";

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                StringBuilder text = new StringBuilder();
                for (BaseMessage m : messages) {
                    text.append(m.getContentAsString());
                }
                if (text.indexOf("A-PROMPT") >= 0) {
                    return new AssistantMessage(A_CANARY);
                }
                if (text.indexOf("S-PROMPT") >= 0) {
                    return new AssistantMessage(S_CANARY);
                }
                return new AssistantMessage(B_CANARY);
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                AssistantMessageChunk body = new AssistantMessageChunk();
                body.setContent(S_CANARY);
                AssistantMessageChunk terminal = new AssistantMessageChunk();
                terminal.setContent("");
                terminal.setFinishReason("stop");
                return List.of(body, terminal).iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    /**
     * Oracle real case: End's template references {@code ${node_a...}} (non-stream) and
     * {@code ${node_s...}} (streaming LLM), but the declared connections only carry
     * {@code node_b -> end}. The missing {@code node_a -> end} edge is auto-completed as a
     * batch edge (mix-mode target), {@code node_s -> end} completes as a stream edge, and
     * end's result carries the batch-read references' data.
     */
    @Test
    void mixModeEndSchemaRef_completesBatchAndStreamEdges() {
        Workflow workflow = load(primaryIr());
        Map<String, List<String>> edges = edges(workflow);

        assertThat(edges.getOrDefault("node_a", List.of()))
                .as("missing non-stream schema-ref edge node_a -> node_end must complete as batch")
                .contains("node_end");
        assertThat(streamEdges(workflow).getOrDefault("node_s", List.of()))
                .as("missing stream schema-ref edge node_s -> node_end must complete as stream")
                .contains("node_end");
        assertThat(streamEdges(workflow).getOrDefault("node_a", List.of()))
                .as("non-stream source must not complete as a stream edge")
                .doesNotContain("node_end");
        assertThat(edgeSet(edges))
                .as("batch completion is append-only: declared edges plus exactly node_a -> node_end")
                .containsExactlyInAnyOrderElementsOf(
                        expectedEdges(
                                "node_start->node_a",
                                "node_start->node_s",
                                "node_start->node_b",
                                "node_b->node_end",
                                "node_a->node_end"));

        WorkflowOutput out = invoke(workflow);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("aMark"))
                .as("end must read node_a's output through the completed batch edge")
                .isEqualTo(A_CANARY);
        assertThat(fields.get("bMark")).isEqualTo(B_CANARY);
        // sMark (the streaming node's ref) is not value-asserted: reading a streaming source's
        // userFields from a batch end is M6/M7/M8 (#406 Phase 4) territory — the stream edge is
        // completed here (asserted above), but batch consumers only gain stream data once the
        // M8 isStreamEdge target gate and stream-frame work land.
    }

    /**
     * Oracle {@code has_stream_ref} gate ({@code ir_converter.py:2030-2032}): a target whose
     * schema references no stream source is not mix-mode and gets no batch completion — the
     * elif branch at {@code ir_converter.py:2047-2053} requires {@code has_stream_ref}. Same
     * shape as fixture {@code test_branch_flow_ir} (End referencing only
     * {@code ${node_start...}}).
     */
    @Test
    void nonMixModeEndSchemaRef_isNotCompleted() {
        Map<String, Object> ir = primaryIr();
        // Drop the streaming node_s: end then references only non-stream node_a / node_b.
        List<Map<String, Object>> components = new ArrayList<>();
        for (Map<String, Object> c : compList(ir)) {
            if (!"node_s".equals(c.get("id"))) {
                components.add(c);
            }
        }
        ir.put("components", components);
        List<Map<String, Object>> connections = new ArrayList<>();
        for (Map<String, Object> c : connList(ir)) {
            boolean touchesNodeS =
                    "node_s".equals(mapOf(c.get("source")).get("componentId"))
                            || "node_s".equals(mapOf(c.get("target")).get("componentId"));
            if (!touchesNodeS) {
                connections.add(c);
            }
        }
        ir.put("connections", connections);

        Workflow workflow = load(ir);
        Map<String, List<String>> edges = edges(workflow);

        assertThat(edges.getOrDefault("node_a", List.of()))
                .as("non-mix-mode target must not receive the missing node_a -> node_end edge")
                .doesNotContain("node_end");
        assertThat(edgeSet(edges))
                .as("no completion edges may appear for a non-mix-mode target")
                .containsExactlyInAnyOrderElementsOf(
                        expectedEdges(
                                "node_start->node_a", "node_start->node_b", "node_b->node_end"));
    }

    /**
     * Oracle {@code _AGGREGATE_TYPES} exclusion: an aggregate target is excluded from
     * schema-ref edge completion even in mix mode — its schema references a streaming source
     * ({@code has_stream_ref} would pass) and a non-stream source, and aggregation is a
     * stream-input-capable type, so the aggregate exclusion is the only gate left blocking
     * {@code node_start -> node_agg} (batch) and {@code node_stream -> node_agg} (stream).
     * Aggregate resolves {@code $ref} fields from io_state; extra triggers would fire COLLECT
     * and skip that path.
     */
    @Test
    void aggregateTargetSchemaRef_isNotAutoCompleted() {
        Workflow workflow = load(aggregateIr());
        Map<String, List<String>> edges = edges(workflow);

        assertThat(edges.getOrDefault("node_start", List.of()))
                .as("mix-mode aggregate target must not receive the missing node_start -> node_agg"
                        + " batch edge")
                .doesNotContain("node_agg");
        assertThat(edgeSet(streamEdges(workflow)))
                .as("mix-mode aggregate target must not receive the missing node_stream -> node_agg"
                        + " stream edge either")
                .isEmpty();
        assertThat(edgeSet(edges))
                .as("no completion edges may appear for the aggregate target")
                .containsExactlyInAnyOrderElementsOf(
                        expectedEdges(
                                "node_start->node_msg",
                                "node_start->node_stream",
                                "node_msg->node_agg",
                                "node_agg->node_end"));
    }

    /**
     * Already-declared pairs are never duplicated by the completion phase (oracle
     * {@code (source_id, target_id) in existing_connections} skip), and special ref roots
     * ({@code ${query}} / {@code ${sys}}) never produce edges.
     */
    @Test
    void alreadyWiredSchemaRef_isNotDuplicated() {
        Map<String, Object> ir = primaryIr();
        List<Map<String, Object>> connections = new ArrayList<>(connList(ir));
        connections.add(conn("node_a", "node_end"));
        connections.add(conn("node_s", "node_end"));
        ir.put("connections", connections);

        Workflow workflow = load(ir);
        Map<String, List<String>> edges = edges(workflow);

        assertThat(countEdge(edges, "node_a", "node_end"))
                .as("declared node_a -> node_end must not be duplicated")
                .isEqualTo(1);
        assertThat(countEdge(edges, "node_b", "node_end"))
                .as("declared node_b -> node_end must not be duplicated")
                .isEqualTo(1);
        assertThat(countEdge(streamEdges(workflow), "node_s", "node_end"))
                .as("declared stream edge node_s -> node_end must not be duplicated")
                .isEqualTo(1);
        assertThat(edgeSet(edges))
                .as("with every schema ref already declared, the batch edge set must stay unchanged")
                .containsExactlyInAnyOrderElementsOf(
                        expectedEdges(
                                "node_start->node_a",
                                "node_start->node_s",
                                "node_start->node_b",
                                "node_b->node_end",
                                "node_a->node_end"));
        assertThat(edgeSet(streamEdges(workflow)))
                .as("only the declared stream edge may exist")
                .containsExactlyInAnyOrderElementsOf(expectedEdges("node_s->node_end"));
    }

    private static Workflow load(Map<String, Object> ir) {
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("wf-m26-schema-ref")
                        .buildContext(StudioEngineTestSupport.context("wf-m26-schema-ref"))
                        .modelMapping(
                                IrModelMapping.filledPlaceholders(
                                        Set.of("gpt-test"), "http://127.0.0.1:9", "k"))
                        .build());
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession("wf-m26-schema-ref", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "m26-schema-ref-query"), session, null);
    }

    /**
     * Primary scenario: node_a (non-stream) and node_s (streaming) hang off start, only
     * {@code node_b -> end} is declared, end's inputs reference all three.
     *
     * @return IR map
     */
    private static Map<String, Object> primaryIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-m26-schema-ref");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        llmNode("node_a", "A-PROMPT", false),
                        llmNode("node_s", "S-PROMPT", true),
                        llmNode("node_b", "B-PROMPT", false),
                        endNode()));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_a"),
                        conn("node_start", "node_s"),
                        conn("node_start", "node_b"),
                        conn("node_b", "node_end")));
        return ir;
    }

    /**
     * Aggregate scenario: the aggregation node's inputs reference both a streaming LLM
     * (mix-mode enabler) and the non-stream start node, while only {@code node_msg -> node_agg}
     * is declared — every completion gate except the aggregate exclusion would pass.
     *
     * @return IR map
     */
    private static Map<String, Object> aggregateIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-m26-agg");
        ir.put(
                "components",
                List.of(startNode(), llmNode("node_stream", "S-PROMPT", true), messageNode(),
                        aggregateNode(), endNode()));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_msg"),
                        conn("node_start", "node_stream"),
                        conn("node_msg", "node_agg"),
                        conn("node_agg", "node_end")));
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of());
        n.put("inputs", Map.of());
        n.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return n;
    }

    private static Map<String, Object> llmNode(String id, String prompt, boolean stream) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://127.0.0.1:9")));
        configs.put("templateContent", List.of(Map.of("role", "user", "content", prompt)));
        configs.put("deployMode", "cloud");
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put("enableHistory", false);
        configs.put("stream", stream);
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "raw_output", "type", "string", "sourceType", "null"))));
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", "jiuwen.LLMComponent");
        n.put("configs", configs);
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    private static Map<String, Object> messageNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_msg");
        n.put("type", "jiuwen.message");
        n.put("configs", Map.of("template", "M26-MSG"));
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of("userFields", Map.of("text", "")));
        return n;
    }

    private static Map<String, Object> aggregateNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_agg");
        n.put("type", "jiuwen.aggregation");
        n.put(
                "configs",
                Map.of("mode", "first-non-null", "groups", Map.of("group1", List.of("a"))));
        // Mix-mode inputs: one streaming ref + one non-stream ref, both un-wired into node_agg.
        n.put(
                "inputs",
                Map.of(
                        "userFields",
                        Map.of(
                                "a",
                                "${node_start.systemFields.query}",
                                "s",
                                "${node_stream.userFields.raw_output}")));
        n.put("outputs", Map.of("userFields", Map.of("group1", "")));
        return n;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{aMark}}{{sMark}}{{bMark}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "aMark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_a.userFields.raw_output}"),
                                        Map.of(
                                                "id",
                                                "sMark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_s.userFields.raw_output}"),
                                        Map.of(
                                                "id",
                                                "bMark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_b.userFields.raw_output}")),
                                "outputs",
                                List.of())));
        Map<String, Object> inputs = new LinkedHashMap<>();
        Map<String, Object> userFields = new LinkedHashMap<>();
        userFields.put("aMark", "${node_a.userFields.raw_output}");
        userFields.put("sMark", "${node_s.userFields.raw_output}");
        userFields.put("bMark", "${node_b.userFields.raw_output}");
        userFields.put("query", "${query}");
        userFields.put("sys", "${sys}");
        inputs.put("userFields", userFields);
        n.put("inputs", inputs);
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> conn(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> compList(Map<String, Object> ir) {
        return (List<Map<String, Object>>) (List<?>) ir.get("components");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> connList(Map<String, Object> ir) {
        return (List<Map<String, Object>>) (List<?>) ir.get("connections");
    }

    private static Map<String, Object> mapOf(Object raw) {
        if (raw instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return Map.of();
    }

    private static Map<String, List<String>> edges(Workflow workflow) {
        if (!(workflow.getInternalDrawable() instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow internal drawable");
        }
        return internal.getConfig().getSpec().getEdges();
    }

    private static Map<String, List<String>> streamEdges(Workflow workflow) {
        if (!(workflow.getInternalDrawable() instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow internal drawable");
        }
        return internal.getConfig().getSpec().getStreamEdges();
    }

    private static Set<String> edgeSet(Map<String, List<String>> edges) {
        Set<String> out = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> e : edges.entrySet()) {
            for (String target : e.getValue()) {
                out.add(e.getKey() + "->" + target);
            }
        }
        return out;
    }

    private static Set<String> expectedEdges(String... pairs) {
        return new LinkedHashSet<>(List.of(pairs));
    }

    private static long countEdge(Map<String, List<String>> edges, String source, String target) {
        return edges.getOrDefault(source, List.of()).stream().filter(target::equals).count();
    }

    private static Map<String, Object> userFields(Object result) {
        if (!(result instanceof Map<?, ?> resultMap)) {
            throw new AssertionError("expected result map, got: " + result);
        }
        Object fields = resultMap.get("userFields");
        if (!(fields instanceof Map<?, ?> fieldMap)) {
            throw new AssertionError("expected userFields map, got: " + result);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        fieldMap.forEach((key, value) -> out.put(String.valueOf(key), value));
        return out;
    }
}
