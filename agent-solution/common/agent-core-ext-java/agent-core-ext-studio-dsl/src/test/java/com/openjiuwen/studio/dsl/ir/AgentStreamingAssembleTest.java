/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowSpec;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.core.workflow.NodeSpec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * H5 parity: {@code jiuwen.agent}/{@code jiuwen.flowAgent} with {@code configs.streaming=true}
 * are stream sources (Python {@code _STREAMING_API_TYPES}).
 *
 * @since 0.1.3
 */
class AgentStreamingAssembleTest {
    @Test
    void agentStreamingTrue_wiresStreamEdgeToEnd() throws Exception {
        IrAssembleResult result = assemble(agentIr(true));
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, List<String>> batchEdges = readEdges(result.workflow());

        assertThat(streamEdges.getOrDefault("node_agent", List.of()))
                .as("streaming agent → end must be stream edge")
                .contains("node_end");
        assertThat(batchEdges.getOrDefault("node_agent", List.of()))
                .as("must not also use batch edge to end")
                .doesNotContain("node_end");

        NodeSpec agentCfg = readSpec(result.workflow()).getCompConfigs().get("node_agent");
        assertThat(agentCfg.getAbilities())
                .as("addStreamConnection promotes STREAM ability")
                .contains(ComponentAbility.STREAM);
    }

    @Test
    void agentStreamingFalse_usesBatchEdge() throws Exception {
        IrAssembleResult result = assemble(agentIr(false));
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, List<String>> batchEdges = readEdges(result.workflow());

        assertThat(streamEdges.getOrDefault("node_agent", List.of())).isEmpty();
        assertThat(batchEdges.getOrDefault("node_agent", List.of())).contains("node_end");
    }

    @Test
    void flowAgentStreamingTrue_wiresStreamEdge() throws Exception {
        Map<String, Object> ir = agentIr(true);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components = (List<Map<String, Object>>) ir.get("components");
        for (Map<String, Object> n : components) {
            if ("node_agent".equals(n.get("id"))) {
                n.put("type", "jiuwen.flowAgent");
            }
        }
        IrAssembleResult result = assemble(ir);
        assertThat(readStreamEdges(result.workflow()).getOrDefault("node_agent", List.of()))
                .contains("node_end");
    }

    private static IrAssembleResult assemble(Map<String, Object> ir) {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://x", "k");
        return StudioIrSdk.loadResult(
                ir,
                IrAssembleContext.builder()
                        .workflowId(String.valueOf(ir.getOrDefault("workflowId", "wf-h5")))
                        .modelMapping(mapping)
                        .build());
    }

    private static Map<String, Object> agentIr(boolean streaming) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-h5-agent-stream");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(node("node_start", "jiuwen.start", Map.of()));
        components.add(node("node_agent", "jiuwen.agent", agentConfigs(streaming)));
        components.add(node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{result}}")));
        ir.put("components", components);
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_agent"),
                        edge("node_agent", "node_end")));
        return ir;
    }

    private static Map<String, Object> agentConfigs(boolean streaming) {
        Map<String, Object> cfg = new LinkedHashMap<>();
        cfg.put("streaming", streaming);
        cfg.put("systemPrompt", "hi");
        cfg.put(
                "model",
                Map.of(
                        "modelName",
                        "agent-model",
                        "modelType",
                        "openai",
                        "extension",
                        Map.of("api_base", "https://x", "api_key", "k")));
        return cfg;
    }

    private static Map<String, Object> node(String id, String type, Map<String, Object> configs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("configs", new LinkedHashMap<>(configs));
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> edge(String src, String tgt) {
        return Map.of(
                "source", Map.of("componentId", src),
                "target", Map.of("componentId", tgt));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, List<String>> readEdges(Workflow workflow) throws Exception {
        Map<String, List<String>> edges = readSpec(workflow).getEdges();
        return edges == null ? Map.of() : edges;
    }

    private static Map<String, List<String>> readStreamEdges(Workflow workflow) throws Exception {
        Map<String, List<String>> edges = readSpec(workflow).getStreamEdges();
        return edges == null ? Map.of() : edges;
    }

    private static WorkflowSpec readSpec(Workflow workflow) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object internal = internalField.get(workflow);
        if (!(internal instanceof BaseWorkflow base)) {
            throw new IllegalStateException("expected BaseWorkflow internal");
        }
        return base.getConfig().getSpec();
    }
}
