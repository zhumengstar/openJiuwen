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
 * Branch must read a code node's invoke bag, not the empty IR outputs placeholder.
 *
 * @since 0.1.2
 */
class CodeUpstreamBranchRouteTest {
    private static final String CANARY = "UPSTREAM_CANARY";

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
    void blankPlaceholderOutputsSchemaIsNull() throws Exception {
        Workflow workflow = load(schemaIr());
        assertThat(outputsSchema(workflow, "node_code"))
                .as("code empty-string outputs must not wipe raw_output")
                .isNull();
        assertThat(outputsSchema(workflow, "node_sv"))
                .as("setvariable empty-string outputs must not wipe the invoke bag")
                .isNull();
        assertThat(outputsSchema(workflow, "node_keep"))
                .as("non-blank IR outputs also omitted (Python never wires outputs_schema)")
                .isNull();
    }

    @Test
    void nonEmptyCodeOutputTakesDefaultBranch() throws Exception {
        assumeTrue(pythonAvailable, "python3 not available");
        WorkflowOutput out = invoke(load(routeIr()));
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("defMark")).isEqualTo(CANARY);
        assertThat(fields.get("ifMark")).isEqualTo("");
    }

    private static Workflow load(Map<String, Object> ir) {
        return StudioIrSdk.loadWorkflow(
                ir, IrAssembleContext.builder().workflowId("wf-code-upstream").build());
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession("wf-code-upstream", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "q"), session, null);
    }

    private static Map<String, Object> schemaIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-code-upstream");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        codeNode("node_code", CANARY, ""),
                        codeNode("node_keep", "keep", "keep"),
                        setVariableNode(),
                        endNode("${node_code.userFields.raw_output}", "${node_code.userFields.raw_output}")));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_code", null), edge("node_code", "node_end", null)));
        return ir;
    }

    private static Map<String, Object> routeIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-code-upstream");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        codeNode("node_up", CANARY, ""),
                        branchNode(),
                        codeNode("node_if", "IF_SENTINEL", ""),
                        codeNode("node_default", CANARY, ""),
                        endNode(
                                "${node_if.userFields.raw_output}",
                                "${node_default.userFields.raw_output}")));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_up", null),
                        edge("node_up", "node_branch", null),
                        edge("node_branch", "node_if", "node_branch-if"),
                        edge("node_branch", "node_default", "default"),
                        edge("node_if", "node_end", null),
                        edge("node_default", "node_end", null)));
        return ir;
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

    private static Map<String, Object> codeNode(String id, String returned, String placeholder) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", id);
        node.put("type", "jiuwen.code");
        node.put(
                "configs",
                Map.of(
                        "language",
                        "python",
                        "exec_env",
                        "local",
                        "code",
                        "def main(args):\n    return {'raw_output': '" + returned + "'}\n"));
        node.put("inputs", Map.of());
        node.put("outputs", Map.of("userFields", Map.of("raw_output", placeholder)));
        return node;
    }

    private static Map<String, Object> setVariableNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_sv");
        node.put("type", "jiuwen.setvariable");
        node.put("configs", Map.of());
        node.put("inputs", Map.of());
        node.put("outputs", Map.of("userFields", Map.of("key0", "")));
        return node;
    }

    private static Map<String, Object> branchNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_branch");
        node.put("type", "jiuwen.branch");
        node.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "id",
                                        "node_branch-if",
                                        "boolExpression",
                                        "(is_empty(${node_up.userFields.raw_output}))"),
                                Map.of("id", "default"))));
        node.put("inputs", Map.of());
        node.put("outputs", Map.of());
        return node;
    }

    private static Map<String, Object> endNode(String ifRef, String defRef) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_end");
        node.put("type", "jiuwen.end");
        node.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{ifMark}}{{defMark}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of("id", "ifMark", "sourceType", "ref", "value", ifRef),
                                        Map.of("id", "defMark", "sourceType", "ref", "value", defRef)),
                                "outputs",
                                List.of())));
        node.put("inputs", Map.of("userFields", Map.of("ifMark", ifRef, "defMark", defRef)));
        node.put("outputs", Map.of("responseContent", ""));
        return node;
    }

    private static Map<String, Object> edge(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        if (branchId != null) {
            source.put("branchId", branchId);
        }
        return Map.of("source", source, "target", Map.of("componentId", to));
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
