/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.NodeSpec;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Align Python IRConverter: Studio IR {@code outputs} must not become Core
 * {@code outputsSchema} for normal nodes. Mixed / all-blank / non-blank-only all omit.
 *
 * @since 0.1.2
 */
class MixedBlankOutputPlaceholderTest {
    private static boolean pythonAvailable;

    @BeforeAll
    static void checkPython() throws Exception {
        try {
            Process process = new ProcessBuilder("python3", "-c", "print(1)").start();
            try (java.io.InputStream out = process.getInputStream();
                    java.io.InputStream err = process.getErrorStream()) {
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                pythonAvailable = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
            }
        } catch (IOException ex) {
            pythonAvailable = false;
        }
    }

    @Test
    void mixedSchemaIsOmittedLikeAllBlank() throws Exception {
        Workflow workflow = load(ir());
        assertThat(outputsSchema(workflow, "node_mix"))
                .as("IR outputs must not become outputsSchema (Python parity)")
                .isNull();
    }

    @Test
    void allBlankSchemaStillDropped() throws Exception {
        Workflow workflow = load(allBlankIr());
        assertThat(outputsSchema(workflow, "node_mix"))
                .as("#355 all-blank outputs still omitted")
                .isNull();
    }

    @Test
    void nonBlankOnlySchemaIsAlsoOmitted() throws Exception {
        Map<String, Object> onlyConst = new LinkedHashMap<>();
        onlyConst.put("b", "CONST");
        Workflow workflow = load(baseIr(Map.of("userFields", onlyConst)));
        assertThat(outputsSchema(workflow, "node_mix"))
                .as("non-blank IR outputs also omitted (Python never wires outputs_schema)")
                .isNull();
    }

    @Test
    void mixedPlaceholderKeepsRealCodeLeafA() throws Exception {
        assumeTrue(pythonAvailable, "python3 not available");
        WorkflowOutput out = invoke(load(ir()));
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("a")).isEqualTo("1");
        assertThat(fields.get("b")).isEqualTo("CONST");
    }

    private static Workflow load(Map<String, Object> document) {
        return StudioIrSdk.loadWorkflow(
                document, IrAssembleContext.builder().workflowId("wf-mix-placeholder").build());
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession(
                        "wf-mix-placeholder", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hello"), session, null);
    }

    private static Map<String, Object> ir() {
        return baseIr(mixedOutputs());
    }

    private static Map<String, Object> allBlankIr() {
        Map<String, Object> blank = new LinkedHashMap<>();
        blank.put("a", "");
        blank.put("b", "");
        return baseIr(Map.of("userFields", blank));
    }

    private static Map<String, Object> mixedOutputs() {
        Map<String, Object> mixed = new LinkedHashMap<>();
        mixed.put("a", "");
        mixed.put("b", "CONST");
        return Map.of("userFields", mixed);
    }

    private static Map<String, Object> baseIr(Map<String, Object> outputs) {
        Map<String, Object> document = new LinkedHashMap<>();
        document.put("schemaVersion", "0.6.0");
        document.put("workflowVersion", "0.6.0");
        document.put("workflowId", "wf-mix-placeholder");
        document.put("components", List.of(startNode(), mixCodeNode(outputs), endNode()));
        document.put(
                "connections",
                List.of(edge("node_start", "node_mix"), edge("node_mix", "node_end")));
        return document;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_start");
        node.put("type", "jiuwen.start");
        node.put("configs", Map.of());
        node.put("inputs", Map.of());
        node.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return node;
    }

    private static Map<String, Object> mixCodeNode(Map<String, Object> outputs) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_mix");
        node.put("type", "jiuwen.code");
        node.put(
                "configs",
                Map.of(
                        "language",
                        "python",
                        "exec_env",
                        "local",
                        "code",
                        "def main(args):\n    return {'a': '1', 'b': 'CONST'}\n"));
        node.put("inputs", Map.of());
        node.put("outputs", outputs);
        return node;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_end");
        node.put("type", "jiuwen.end");
        node.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{a}}|{{b}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "a",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_mix.userFields.a}"),
                                        Map.of(
                                                "id",
                                                "b",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_mix.userFields.b}")),
                                "outputs",
                                List.of())));
        node.put(
                "inputs",
                Map.of(
                        "userFields",
                        Map.of(
                                "a",
                                "${node_mix.userFields.a}",
                                "b",
                                "${node_mix.userFields.b}")));
        node.put("outputs", Map.of("responseContent", ""));
        return node;
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static Map<String, Object> userFields(Object result) {
        if (!(result instanceof Map<?, ?> resultMap)) {
            throw new AssertionError("expected result map, got " + result);
        }
        Object fields = resultMap.get("userFields");
        if (!(fields instanceof Map<?, ?> fieldMap)) {
            throw new AssertionError("expected userFields map, got " + result);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        fieldMap.forEach((key, value) -> out.put(String.valueOf(key), value));
        return out;
    }

    private static Object outputsSchema(Workflow workflow, String compId) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(compId);
        assertThat(nodeConfig).isNotNull();
        return nodeConfig.getIoConfigs().getOutputsSchema();
    }
}
