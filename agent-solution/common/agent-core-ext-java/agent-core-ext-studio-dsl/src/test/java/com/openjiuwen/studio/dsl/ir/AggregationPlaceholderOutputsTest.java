/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.NodeSpec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * SIT e2 residual: aggregation {@code outputs.userFields.group1=""} must not wipe the
 * computed group before End binds {@code ${node_agg.userFields.group1}}.
 *
 * @since 0.1.2
 */
class AggregationPlaceholderOutputsTest {
    private static final String CANARY = "AGG_GROUP_CANARY";

    @Test
    void aggregationPlaceholderOutputsSchemaIsNull() throws Exception {
        Workflow workflow = load();
        assertThat(outputsSchema(workflow, "node_agg").orElse(null))
                .as("aggregation empty-string outputs must not wipe group1")
                .isNull();
    }

    @Test
    void endReceivesAggregatedGroupInsteadOfPlaceholder() {
        WorkflowOutput out = invoke(load());
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult())).contains(CANARY);
    }

    private static Workflow load() {
        return StudioIrSdk.loadWorkflow(
                ir(), IrAssembleContext.builder().workflowId("wf-e2-agg").build());
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession("wf-e2-agg", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", CANARY), session, null);
    }

    private static Map<String, Object> ir() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-e2-agg");
        ir.put("components", List.of(startNode(), aggNode(), endNode()));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_agg"), edge("node_agg", "node_end")));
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

    private static Map<String, Object> aggNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_agg");
        n.put("type", "jiuwen.aggregation");
        n.put(
                "configs",
                Map.of("mode", "first-non-null", "groups", Map.of("group1", List.of("a"))));
        n.put(
                "inputs",
                Map.of("userFields", Map.of("a", "${node_start.systemFields.query}")));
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
                        "{{result}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "result",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_agg.userFields.group1}")),
                                "outputs",
                                List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", "${node_agg.userFields.group1}")));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static Optional<Map<String, Object>> outputsSchema(Workflow workflow, String compId)
            throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(compId);
        assertThat(nodeConfig).isNotNull();
        com.openjiuwen.core.workflow.SchemaOrTransformer schema =
                nodeConfig.getIoConfigs().getOutputsSchema();
        return Optional.ofNullable(schema)
                .map(com.openjiuwen.core.workflow.SchemaOrTransformer::getSchema);
    }

    private static String flatten(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence cs) {
            return cs.toString();
        }
        if (result instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                sb.append(flatten(item));
            }
            return sb.toString();
        }
        if (result instanceof Map<?, ?> map) {
            StringBuilder sb = new StringBuilder();
            for (Object value : map.values()) {
                sb.append(flatten(value));
            }
            return sb.toString();
        }
        return String.valueOf(result);
    }
}
