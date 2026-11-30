/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Regression: {@code jiuwen.workflowComposite} inside {@code loopBody} must assemble
 * as a sub-workflow unit, matching top-level dispatch.
 *
 * @since 0.1.2
 */
class LoopBodySubWorkflowAssembleTest {
    @Test
    void loopBodyCompositeAssemblesAsSubWorkflow() {
        AtomicInteger loads = new AtomicInteger();
        Workflow workflow = assembleLoopBody("jiuwen.workflowComposite", loads);
        assertThat(workflow).isNotNull();
        assertThat(loads.get())
                .as("loop body composite must use createSubWorkflowComponent (child IR snapshot)")
                .isEqualTo(1);
    }

    @Test
    void loopBodySubWorkflowAliasAssembles() {
        AtomicInteger loads = new AtomicInteger();
        Workflow workflow = assembleLoopBody("jiuwen.subWorkflow", loads);
        assertThat(workflow).isNotNull();
        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    void topLevelCompositeStillAssembles() {
        AtomicInteger loads = new AtomicInteger();
        Map<String, Object> ir = topLevelIr("jiuwen.workflowComposite");
        Workflow workflow = StudioIrSdk.loadWorkflow(ir, context(loads));
        assertThat(workflow).isNotNull();
        assertThat(loads.get()).isEqualTo(1);
    }

    @Test
    void nestedLoopThenCompositeAssembles() {
        AtomicInteger loads = new AtomicInteger();
        Map<String, Object> ir = nestedLoopIr();
        IrAssembleResult result = StudioIrSdk.loadResult(ir, context(loads));
        IrAssembleTopologySnapshot snap = IrAssembleTopologySnapshot.from(result, ir);
        assertThat(result.workflow()).isNotNull();
        assertThat(loads.get())
                .as("inner loop is loop-owned, so child IR snapshot loads once")
                .isEqualTo(1);
        assertNestedLoopRootAndBody(snap, result);
    }

    /**
     * Root registration vs loop-owned body for outer → inner loop → composite.
     *
     * @param snap topology snapshot
     * @param result assemble result
     */
    private static void assertNestedLoopRootAndBody(
            IrAssembleTopologySnapshot snap, IrAssembleResult result) {
        assertThat(snap.componentIds())
                .as("inner loop is owned by the outer LoopGroup; only outer_loop is a root component")
                .contains("outer_loop", "node_start", "node_end")
                .doesNotContain("inner_loop", "body_composite");
        assertThat(result.nodeConfigs().keySet())
                .as("recursive assemble records outer, inner, and composite")
                .contains("outer_loop", "inner_loop", "body_composite");
    }

    /**
     * Assemble loop IR whose body is a nested-workflow node of {@code type}.
     *
     * @param compositeType IR type of the loop body node
     * @param loads child IR load counter
     * @return assembled workflow
     */
    private static Workflow assembleLoopBody(String compositeType, AtomicInteger loads) {
        return StudioIrSdk.loadWorkflow(loopIr(compositeType), context(loads));
    }

    /**
     * Build assemble context with a counting child IR loader.
     *
     * @param loads child IR load counter
     * @return context
     */
    private static IrAssembleContext context(AtomicInteger loads) {
        return IrAssembleContext.builder()
                .workflowId("repro-loop-composite")
                .childIrLoader(path -> {
                    loads.incrementAndGet();
                    return childIr();
                })
                .build();
    }

    /**
     * Minimal loop + composite IR.
     *
     * @param compositeType body node type
     * @return IR map
     */
    private static Map<String, Object> loopIr(String compositeType) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-loop-composite");
        ir.put("workflowName", "repro-loop-composite");
        ir.put("components", List.of(startNode(), loopNode(), compositeNode(compositeType), endNode()));
        ir.put("connections", List.of(edge("node_start", "node_loop"), edge("node_loop", "node_end")));
        return ir;
    }

    /**
     * Outer loop → nested loop → composite IR.
     *
     * @return IR map
     */
    private static Map<String, Object> nestedLoopIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-nested-loop");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        loopNode("outer_loop", List.of("inner_loop")),
                        loopNode("inner_loop", List.of("body_composite")),
                        compositeNode("jiuwen.workflowComposite"),
                        endNode()));
        ir.put("connections", List.of(edge("node_start", "outer_loop"), edge("outer_loop", "node_end")));
        return ir;
    }

    /**
     * Top-level start → composite → end IR.
     *
     * @param compositeType nested-workflow type
     * @return IR map
     */
    private static Map<String, Object> topLevelIr(String compositeType) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-top-composite");
        ir.put("components", List.of(startNode(), compositeNode(compositeType), endNode()));
        ir.put(
                "connections",
                List.of(edge("node_start", "body_composite"), edge("body_composite", "node_end")));
        return ir;
    }

    /**
     * Child workflow IR snapshot.
     *
     * @return IR map
     */
    private static Map<String, Object> childIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "child-wf");
        ir.put("components", List.of(startNode(), endNode()));
        ir.put("connections", List.of(edge("node_start", "node_end")));
        return ir;
    }

    /**
     * Start node.
     *
     * @return component map
     */
    private static Map<String, Object> startNode() {
        return node("node_start", "jiuwen.start", Map.of());
    }

    /**
     * Loop node listing {@code body_composite}.
     *
     * @return component map
     */
    private static Map<String, Object> loopNode() {
        return loopNode("node_loop", List.of("body_composite"));
    }

    /**
     * Loop node with the given body ids.
     *
     * @param id loop component id
     * @param bodyIds loopBody ids
     * @return component map
     */
    private static Map<String, Object> loopNode(String id, List<String> bodyIds) {
        return node(
                id,
                "jiuwen.loop",
                Map.of(
                        "loopType",
                        "arrayLoop",
                        "loopBody",
                        bodyIds,
                        "breakCondition",
                        "(${" + id + ".index} > 1)"));
    }

    /**
     * Nested-workflow body node.
     *
     * @param type IR type
     * @return component map
     */
    private static Map<String, Object> compositeNode(String type) {
        return node(
                "body_composite",
                type,
                Map.of("reference", Map.of("path", "ir/child.json", "id", "child-wf")));
    }

    /**
     * End node.
     *
     * @return component map
     */
    private static Map<String, Object> endNode() {
        return node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", false));
    }

    /**
     * Component map with empty inputs/outputs.
     *
     * @param id component id
     * @param type IR type
     * @param configs configs
     * @return component map
     */
    private static Map<String, Object> node(String id, String type, Map<String, Object> configs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("name", id);
        Map<String, Object> cfg = configs == null ? new LinkedHashMap<>() : new LinkedHashMap<>(configs);
        if ("jiuwen.end".equals(type)) {
            Object tpl = cfg.get("responseTemplate");
            if (tpl == null || String.valueOf(tpl).isEmpty()) {
                cfg.put("responseTemplate", "{{answer}}");
            }
        }
        n.put("configs", cfg);
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    /**
     * Connection edge.
     *
     * @param from source id
     * @param to target id
     * @return connection map
     */
    private static Map<String, Object> edge(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }
}
