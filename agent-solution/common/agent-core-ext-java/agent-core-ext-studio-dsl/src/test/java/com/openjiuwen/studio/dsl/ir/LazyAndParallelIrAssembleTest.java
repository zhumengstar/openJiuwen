/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.workflow.Workflow;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests for lazy sub-workflow and parallel join IR assemble.
 *
 * @since 0.1.1
 */
class LazyAndParallelIrAssembleTest {
    @Test
    void missingChildIrWarnsAndSkipsWithoutFailingAssemble() {
        Map<String, Object> parentIr =
                parentWithSub("parent-wf", "child-wf", "workflow/ir/child/child.json");
        IrAssembleContext ctx = IrAssembleContext.builder()
                .workflowId("parent-wf")
                .childIrLoader(path -> Map.of())
                .build();

        Workflow parent = IrWorkflowAssembler.assemble(parentIr, ctx);
        assertThat(parent).isNotNull();
    }

    @Test
    void subWorkflowIsLazyUntilInvoke() {
        AtomicInteger builds = new AtomicInteger();
        Map<String, Object> childIr = minimalWorkflow("child-wf", "node_start", "node_end");
        Map<String, Object> parentIr = parentWithSub("parent-wf", "child-wf", "workflow/ir/child/child.json");

        IrAssembleContext ctx = IrAssembleContext.builder()
                .workflowId("parent-wf")
                .childIrLoader(path -> {
                    builds.incrementAndGet();
                    return childIr;
                })
                .build();

        Workflow parent = IrWorkflowAssembler.assemble(parentIr, ctx);
        assertThat(builds.get()).isEqualTo(1); // loader called once at assemble to snapshot IR

        // Find lazy component — re-assemble with counting builder via direct LazySubWorkflowComponent
        AtomicInteger graphBuilds = new AtomicInteger();
        LazySubWorkflowComponent lazy = new LazySubWorkflowComponent(() -> {
            graphBuilds.incrementAndGet();
            return IrWorkflowAssembler.assemble(
                    childIr, IrAssembleContext.builder().workflowId("child-wf").build());
        });
        assertThat(lazy.graphInvoker()).isTrue();
        assertThat(lazy.componentType()).isEqualTo("SubWorkflowComponent");
        assertThat(lazy.isMaterialized()).isFalse();
        lazy.materialize();
        assertThat(lazy.isMaterialized()).isTrue();
        assertThat(graphBuilds.get()).isEqualTo(1);
        lazy.materialize();
        assertThat(graphBuilds.get()).isEqualTo(1);

        assertThat(parent).isNotNull();
    }

    @Test
    void parallelJoinPlanRewritesTerminals() {
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edge("fork", "laneA", "p1", null));
        connections.add(edge("fork", "laneB", "p1", null));
        connections.add(edgeJoin("laneA", "join", "p1"));
        connections.add(edgeJoin("laneB", "join", "p1"));

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("fork", Map.of("id", "fork", "type", "jiuwen.start"));
        nodes.put("laneA", Map.of("id", "laneA", "type", "jiuwen.code"));
        nodes.put("laneB", Map.of("id", "laneB", "type", "jiuwen.code"));
        nodes.put(
                "join",
                Map.of(
                        "id",
                        "join",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));

        // Need fork edges marked with parallelBranchId on source for fork_groups
        connections.clear();
        connections.add(edgeParallelSource("fork", "laneA", "p1"));
        connections.add(edgeParallelSource("fork", "laneB", "p1"));
        connections.add(edgeJoin("laneA", "join", "p1"));
        connections.add(edgeJoin("laneB", "join", "p1"));

        ParallelJoinPlan plan = ParallelJoinPlan.build(connections, nodes);
        assertThat(plan.doneNodes()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(plan.rewriteTarget("laneA", "join", null).orElse(null)).isNotBlank();
        assertThat(plan.rewriteTarget("laneB", "join", null).orElse(null)).isNotBlank();
        assertThat(plan.joinTargets()).contains("join");
    }

    @Test
    void loopInjectsBodyEdgesFromIrConnections() {
        Map<String, Object> ir = loopWithBodyEdgeIr("loop-wf");
        Workflow wf = StudioIrSdk.loadWorkflow(ir);
        assertThat(wf).isNotNull();
    }

    @Test
    void loopDerivedBodyConnectionsStayOutOfHeldNodeConfigs() {
        Map<String, Object> ir = loopWithBodyEdgeIr("loop-held-cfg");
        IrAssembleResult result =
                StudioIrSdk.loadResult(
                        ir, IrAssembleContext.builder().workflowId("loop-held-cfg").build());
        Map<String, Object> held = result.nodeConfigs().get("node_loop");
        assertThat(held)
                .isNotNull()
                .doesNotContainKey("connections")
                .doesNotContainKey("loopConnections");
        assertThat(IrDeclarationFidelity.diffAgainstIr(IrAssembleTopologySnapshot.from(result, ir), ir))
                .isEmpty();
    }

    @Test
    void loopKeepsDeclaredConnectionsInHeldNodeConfigs() {
        Map<String, Object> ir = loopWithBodyEdgeIr("loop-declared-conn");
        @SuppressWarnings("unchecked")
        Map<String, Object> loopNode =
                ((List<Map<String, Object>>) ir.get("components"))
                        .stream()
                        .filter(c -> "node_loop".equals(c.get("id")))
                        .findFirst()
                        .orElseThrow();
        Map<String, Object> configs = new LinkedHashMap<>((Map<String, Object>) loopNode.get("configs"));
        configs.put("connections", List.of(Map.of("from", "body1", "to", "body2")));
        loopNode.put("configs", configs);

        IrAssembleResult result =
                StudioIrSdk.loadResult(
                        ir, IrAssembleContext.builder().workflowId("loop-declared-conn").build());
        Map<String, Object> held = result.nodeConfigs().get("node_loop");
        assertThat(held).containsKey("connections");
        assertThat(IrDeclarationFidelity.diffAgainstIr(IrAssembleTopologySnapshot.from(result, ir), ir))
                .isEmpty();
    }

    /**
     * Minimal loop IR with a body→body edge only on top-level connections.
     *
     * @param workflowId workflow id
     * @return IR map
     */
    private static Map<String, Object> loopWithBodyEdgeIr(String workflowId) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", workflowId);
        ir.put("workflowName", workflowId);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("node_start", "jiuwen.start", Map.of()));
        components.add(comp(
                "node_loop",
                "jiuwen.loop",
                Map.of(
                        "loopType", "arrayLoop",
                        "loopBody", List.of("body1", "body2"),
                        "breakCondition", "(${node_loop.index} > 1)")));
        components.add(comp("body1", "jiuwen.message", Map.of("template", "a")));
        components.add(comp("body2", "jiuwen.message", Map.of("template", "b")));
        components.add(comp("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}")));
        ir.put("components", components);
        ir.put(
                "connections",
                List.of(
                        simpleEdge("node_start", "node_loop"),
                        simpleEdge("body1", "body2"),
                        simpleEdge("node_loop", "node_end")));
        return ir;
    }

    private static Map<String, Object> minimalWorkflow(String id, String start, String end) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", id);
        ir.put("workflowName", id);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        comp(start, "jiuwen.start", Map.of()),
                        comp(end, "jiuwen.end", Map.of())));
        ir.put("connections", List.of(simpleEdge(start, end)));
        return ir;
    }

    private static Map<String, Object> parentWithSub(String id, String childId, String path) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", id);
        ir.put("workflowName", id);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        comp("node_start", "jiuwen.start", Map.of()),
                        comp(
                                "node_sub",
                                "jiuwen.subWorkflow",
                                Map.of("reference", Map.of("path", path, "id", childId))),
                        comp("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(simpleEdge("node_start", "node_sub"), simpleEdge("node_sub", "node_end")));
        return ir;
    }

    private static Map<String, Object> comp(String id, String type, Map<String, Object> configs) {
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

    private static Map<String, Object> simpleEdge(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edgeParallelSource(String from, String to, String parallelId) {
        return Map.of(
                "source", Map.of("componentId", from, "parallelBranchId", parallelId),
                "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edge(String from, String to, String parallelId, String branch) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        if (parallelId != null) {
            source.put("parallelBranchId", parallelId);
        }
        if (branch != null) {
            source.put("branchId", branch);
        }
        return Map.of("source", source, "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edgeJoin(String from, String to, String parallelId) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to, "parallelBranchId", parallelId));
    }
}
