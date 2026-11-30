/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.core.workflow.NodeSpec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Regression: {@code jiuwen.end} with {@code isStreamOut=true} must keep a batch-in
 * ability ({@link ComponentAbility#STREAM}) so {@link Workflow#invoke} is not
 * TRANSFORM-only silent-empty.
 *
 * @since 0.1.2
 */
class IrEndStreamOutAbilityTest {
    @Test
    void streamOut_batchOnly_registersStreamAndResult() throws Exception {
        Workflow workflow = loadMinimal(true, "repro-end-stream");
        assertThat(endAbilities(workflow, "node_end"))
                .as("batch-only + isStreamOut must register STREAM, not TRANSFORM-only")
                .contains(ComponentAbility.STREAM)
                .doesNotContain(ComponentAbility.TRANSFORM);
        WorkflowOutput out = invokeCity(workflow, "repro-end-stream");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(out.getResult()).as("streaming end invoke must not return empty").isNotNull();
        assertThat(flattenResult(out.getResult())).contains("shanghai");
    }

    @Test
    void streamOutFalse_registersInvokeAndResult() throws Exception {
        Workflow workflow = loadMinimal(false, "repro-end-batch");
        assertThat(endAbilities(workflow, "node_end")).contains(ComponentAbility.INVOKE);
        WorkflowOutput out = invokeCity(workflow, "repro-end-batch");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flattenResult(out.getResult())).contains("shanghai");
    }

    @Test
    void streamOut_llmStreamEdge_registersTransformOnly() throws Exception {
        Workflow workflow = loadStreamInIr();
        // Python IRConverter: for isStreamOut ends it passes stream_inputs_schema (TRANSFORM)
        // and no batch inputs_schema. Adding an empty batch schema on top registered STREAM as
        // well, and that path rendered the End template against unresolved inputs — the answer
        // degraded to the missing-placeholder token "$result" instead of the streamed LLM output
        // (dryrun case66 chatwlk greeting).
        assertThat(endAbilities(workflow, "node_end"))
                .containsExactly(ComponentAbility.TRANSFORM);
    }

    /**
     * Load the minimal start→end IR.
     *
     * @param streamOut end isStreamOut flag
     * @param workflowId workflow id
     * @return assembled workflow
     */
    private static Workflow loadMinimal(boolean streamOut, String workflowId) {
        return StudioIrSdk.loadWorkflow(
                minimalIr(streamOut), IrAssembleContext.builder().workflowId(workflowId).build());
    }

    /**
     * Invoke with fixed city payload.
     *
     * @param workflow assembled workflow
     * @param sessionNs session namespace / workflow id
     * @return invoke output
     */
    private static WorkflowOutput invokeCity(Workflow workflow, String sessionNs) {
        WorkflowSession session =
                new WorkflowSession(sessionNs, null, null, InMemoryState.create(), null);
        return workflow.invoke(Map.of("query", "hello", "city", "shanghai"), session, null);
    }

    /**
     * Assemble IR with LLM stream edge into end.
     *
     * @return assembled workflow
     */
    private static Workflow loadStreamInIr() {
        Map<String, Object> ir = streamInIr();
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("repro-end-stream-in")
                        .modelMapping(mapping)
                        .build());
    }

    /**
     * Build stream-in IR (start→llm→end).
     *
     * @return IR map
     */
    private static Map<String, Object> streamInIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-end-stream-in");
        ir.put("components", List.of(startStub(), llmStreamNode(), endStreamInNode()));
        ir.put("connections", List.of(edge("node_start", "node_llm"), edge("node_llm", "node_end")));
        return ir;
    }

    /**
     * Build minimal start→end IR.
     *
     * @param streamOut end isStreamOut flag
     * @return IR map
     */
    private static Map<String, Object> minimalIr(boolean streamOut) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowId", "repro-end-stream");
        ir.put("workflowName", "end stream switch repro");
        ir.put("workflowVersion", "0.6.0");
        ir.put("metadata", Map.of());
        ir.put("configs", Map.of());
        ir.put("components", List.of(startNode(), endNode(streamOut)));
        ir.put("connections", List.of(edge("node_start", "node_end")));
        return ir;
    }

    /**
     * Start node with query/city fields.
     *
     * @return component map
     */
    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", startConfigs());
        n.put("inputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of("city", "")));
        n.put("outputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of("city", "")));
        return n;
    }

    /**
     * Start configs for query/city I/O.
     *
     * @return configs map
     */
    private static Map<String, Object> startConfigs() {
        return Map.of(
                "systemFields",
                Map.of("inputs", List.of(field("query")), "outputs", List.of(field("query"))),
                "userFields",
                Map.of("inputs", List.of(field("city")), "outputs", List.of(field("city"))));
    }

    /**
     * End node referencing start.city.
     *
     * @param streamOut isStreamOut flag
     * @return component map
     */
    private static Map<String, Object> endNode(boolean streamOut) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put("configs", endConfigs(streamOut));
        n.put("inputs", Map.of("userFields", Map.of("result", "${node_start.userFields.city}")));
        return n;
    }

    /**
     * End configs with response template.
     *
     * @param streamOut isStreamOut flag
     * @return configs map
     */
    private static Map<String, Object> endConfigs(boolean streamOut) {
        Map<String, Object> ref = new LinkedHashMap<>();
        ref.put("sourceType", "ref");
        ref.put("id", "result");
        ref.put("type", "string");
        ref.put("value", "${node_start.userFields.city}");
        ref.put("required", true);
        return Map.of(
                "responseMode",
                "text",
                "responseTemplate",
                "{{result}}",
                "isStreamOut",
                streamOut,
                "enable_history",
                false,
                "userFields",
                Map.of("inputs", List.of(ref), "outputs", List.of()),
                "systemFields",
                Map.of("inputs", List.of(), "outputs", List.of()));
    }

    /**
     * Minimal start stub for stream-in IR.
     *
     * @return component map
     */
    private static Map<String, Object> startStub() {
        return Map.of("id", "node_start", "type", "jiuwen.start", "configs", Map.of());
    }

    /**
     * LLM node with stream=true.
     *
     * @return component map
     */
    private static Map<String, Object> llmStreamNode() {
        return Map.of(
                "id",
                "node_llm",
                "type",
                "jiuwen.LLMComponent",
                "configs",
                Map.of("stream", true, "model", Map.of("modelName", "m1", "modelType", "OpenAI")));
    }

    /**
     * End node for stream-in IR.
     *
     * @return component map
     */
    private static Map<String, Object> endStreamInNode() {
        return Map.of(
                "id",
                "node_end",
                "type",
                "jiuwen.end",
                "configs",
                Map.of("isStreamOut", true, "responseTemplate", "{{result}}"),
                "inputs",
                Map.of("userFields", Map.of("result", "${node_start.query}")));
    }

    /**
     * Build a simple edge.
     *
     * @param src source id
     * @param tgt target id
     * @return connection map
     */
    private static Map<String, Object> edge(String src, String tgt) {
        return Map.of(
                "source", Map.of("componentId", src), "target", Map.of("componentId", tgt));
    }

    /**
     * Build an input field descriptor.
     *
     * @param id field id
     * @return field map
     */
    private static Map<String, Object> field(String id) {
        return Map.of("sourceType", "input", "id", id, "type", "string");
    }

    /**
     * Read end node abilities from assembled workflow.
     *
     * @param workflow assembled workflow
     * @param endId end component id
     * @return ability list
     * @throws Exception reflection failure
     */
    private static List<ComponentAbility> endAbilities(Workflow workflow, String endId)
            throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(endId);
        assertThat(nodeConfig).as("end NodeConfig").isNotNull();
        return nodeConfig.getAbilities();
    }

    /**
     * Flatten invoke result for assertions.
     *
     * @param result workflow result
     * @return flattened text
     */
    private static String flattenResult(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof List<?> list) {
            return list.stream().map(IrEndStreamOutAbilityTest::flattenOne).collect(Collectors.joining(" "));
        }
        return flattenOne(result);
    }

    /**
     * Flatten one result item.
     *
     * @param item result item
     * @return text
     */
    private static String flattenOne(Object item) {
        if (item instanceof OutputSchema schema) {
            return String.valueOf(schema.getPayload());
        }
        return String.valueOf(item);
    }
}
