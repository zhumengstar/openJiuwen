/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * E13 downstream regression: the aggregation node's node-level {@code inputs.userFields} ships in
 * the canvas LIST form ({@code [{id, sourceType, value}, ...]}). Python
 * {@code IRConverter._convert_schema} compacts such lists via {@code _compact_named_input_items}
 * into a named dict; without the same compaction the Java assembler drops the whole schema, the
 * aggregation reads an empty input bag and {@code group1} never carries the branch canary
 * (SIT E13: {@code user_fields.result=""}).
 *
 * @since 0.1.3
 */
class AggregationCanvasListInputsTest {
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
    void listShapedInputsUserFieldsCompactedAndAggregated() {
        assumeTrue(pythonAvailable, "python3 not available");
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        aggregationListInputsIr(),
                        IrAssembleContext.builder()
                                .workflowId("wf-agg-canvas-list")
                                .buildContext(StudioEngineTestSupport.context("wf-agg-canvas-list"))
                                .build());

        WorkflowSession session =
                new WorkflowSession("wf-agg-canvas-list", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "mcp-check"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        // group1 = first-non-null([a, b])：a=PATH=IF（哨兵执行），b=缺失节点（null）
        assertThat(fields.get("result"))
                .as("aggregation must lift the IF-branch canary from the compacted list inputs")
                .isEqualTo("PATH=IF");
    }

    /**
     * E13 shape (simplified): start → code sentinel → aggregation(list-form inputs) → end.
     *
     * @return IR map
     */
    private static Map<String, Object> aggregationListInputsIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-agg-canvas-list");
        ir.put("components", List.of(startNode(), codeSentinelNode(), aggregationNode(), endNode()));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_if_sentinel"),
                        conn("node_if_sentinel", "node_agg"),
                        conn("node_agg", "node_end")));
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("id", "node_start");
        start.put("type", "jiuwen.start");
        start.put("configs", Map.of());
        start.put("inputs", Map.of());
        start.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return start;
    }

    private static Map<String, Object> codeSentinelNode() {
        Map<String, Object> sentinel = new LinkedHashMap<>();
        sentinel.put("id", "node_if_sentinel");
        sentinel.put("type", "jiuwen.code");
        sentinel.put(
                "configs",
                Map.of(
                        "language", "python",
                        "exec_env", "local",
                        "code", "def main(args):\n    return {'raw_output': 'PATH=IF'}\n"));
        sentinel.put("inputs", Map.of());
        sentinel.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return sentinel;
    }

    /**
     * Canvas 列表形态（非 dict）inputs：oracle {@code _compact_named_input_items} 压缩为
     * {@code {a: ref, b: ref}}。
     *
     * @return aggregation node map
     */
    private static Map<String, Object> aggregationNode() {
        Map<String, Object> agg = new LinkedHashMap<>();
        agg.put("id", "node_agg");
        agg.put("type", "jiuwen.aggregation");
        agg.put(
                "configs",
                Map.of(
                        "mode", "first-non-null",
                        "groups", Map.of("group1", List.of("a", "b")),
                        "userFields", Map.of("inputs", List.of(), "outputs", List.of())));
        agg.put(
                "inputs",
                Map.of(
                        "userFields",
                        List.of(
                                Map.of(
                                        "id", "a",
                                        "sourceType", "ref",
                                        "type", "string",
                                        "required", true,
                                        "value", "${node_if_sentinel.userFields.raw_output}"),
                                Map.of(
                                        "id", "b",
                                        "sourceType", "ref",
                                        "type", "string",
                                        "required", true,
                                        "value", "${node_missing_sentinel.userFields.raw_output}"))));
        agg.put("outputs", Map.of("userFields", Map.of("group1", "")));
        return agg;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode", "directResponse",
                        "responseTemplate", "{{result}}",
                        "isStreamOut", false,
                        "userFields", Map.of("inputs", List.of(), "outputs", List.of())));
        end.put("inputs", Map.of("userFields", Map.of("result", "${node_agg.userFields.group1}")));
        end.put("outputs", Map.of("userFields", Map.of()));
        return end;
    }

    private static Map<String, Object> conn(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> userFields(Object result) {
        if (result instanceof Map<?, ?> map && map.get("userFields") instanceof Map<?, ?> uf) {
            Map<String, Object> fields = new LinkedHashMap<>();
            uf.forEach((k, v) -> fields.put(String.valueOf(k), v));
            return fields;
        }
        return new LinkedHashMap<>();
    }
}
