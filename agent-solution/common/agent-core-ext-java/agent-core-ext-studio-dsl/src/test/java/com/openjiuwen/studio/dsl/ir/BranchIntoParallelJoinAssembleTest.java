/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.state.WorkflowCommitState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowSpec;
import com.openjiuwen.core.workflow.internal.WorkflowRuntimeSession;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Studio remittance shape: branch default edge into a parallel join that is a
 * {@code jiuwen.code} node. Router must still reach the join code after
 * {@code _parallel_done__*} (field evidence: DSL skipped {@code node_1751446426515}).
 *
 * @since 0.1.2
 */
class BranchIntoParallelJoinAssembleTest {
    private static boolean pythonAvailable;

    @BeforeAll
    static void checkPython() throws InterruptedException {
        try {
            Process process = new ProcessBuilder("python3", "-c", "print(1)")
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
            try (java.io.InputStream out = process.getInputStream();
                    java.io.InputStream err = process.getErrorStream()) {
                // Redirected streams are empty; keep explicit stream handling consistent with other probes.
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                pythonAvailable = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
            } finally {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
            }
        } catch (IOException e) {
            pythonAvailable = false;
        }
    }

    @BeforeEach
    void requirePython() {
        assumeTrue(pythonAvailable, "python3 not available");
    }

    @Test
    void branchDefaultIntoParallelJoin_wiresDoneThenJoinAndRunsJoinCode() throws Exception {
        Map<String, Object> ir = remittanceLikeIr();
        IrAssembleResult result = assemble(ir);
        Workflow workflow = result.workflow();
        Map<String, List<String>> edges = readEdges(workflow);
        Map<String, NodeSpec> configs = readSpec(workflow).getCompConfigs();

        ParallelJoinPlan plan = ParallelJoinPlan.build(connectionsOf(ir), nodesOf(ir));
        assertThat(plan.joinTargets()).contains("join_code");
        String done =
                plan.rewriteTarget("branch", "join_code", "branch-default").orElse(null);
        assertThat(done)
                .as("branch default terminal must rewrite to a lane-done")
                .isNotBlank()
                .startsWith("_parallel_done__");
        assertThat(configs).containsKey(done);
        assertThat(edges.getOrDefault(done, List.of()))
                .as("lane-done must connect into the join code node")
                .contains("join_code");

        WorkflowSession session =
                new WorkflowSession("wf", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "go-default"), session, null);
        // waitForAll join: if lane-dones never release the barrier, invoke hangs / times out.
        // COMPLETED after both _parallel_done__* means join_code was scheduled (field bug: session
        // ended after parallel_done with no bare join INVOKE).
        assertThat(out.getState())
                .as("join code must run after active parallel_done barriers")
                .isEqualTo(WorkflowExecutionState.COMPLETED);
    }

    /**
     * Remittance fan-in: several {@code parallelBranchId} edges hit the code join, but only
     * some are reachable from the fork. An unreachable fan-in must not sit on the join's
     * AND barrier (field: three {@code _parallel_done} succeed, bare join never batch-in).
     *
     * @throws Exception when assemble or workflow invocation fails
     */
    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void unreachableParallelFanIn_doesNotBlockJoinCode() throws Exception {
        Map<String, Object> ir = remittanceLikeIr();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components =
                (List<Map<String, Object>>) ir.get("components");
        components.add(comp("straggler", "jiuwen.code", codeReturning("lane", "x")));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> connections =
                (List<Map<String, Object>>) ir.get("connections");
        connections.add(edgeJoin("straggler", "join_code", "p1"));

        Workflow workflow = assemble(ir).workflow();
        assertThat(readEdges(workflow).getOrDefault("straggler", List.of()))
                .doesNotContain("join_code");
        WorkflowSession session =
                new WorkflowSession("wf", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "go-default"), session, null);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
    }

    /**
     * Same lane ends in mutually exclusive branch arms (if / default) that both fan into the
     * join. Assemble-time OR: one lane-done is enough when only default runs (Python barrier
     * OR-group / invoke lane-done without wait_for_all).
     *
     * @throws Exception when assemble or workflow invocation fails
     */
    @Test
    @Timeout(value = 20, unit = TimeUnit.SECONDS)
    void mutuallyExclusiveBranchArms_shareLaneDoneAndReleaseJoin() throws Exception {
        Map<String, Object> ir = exclusiveArmsIr();
        ParallelJoinPlan plan = ParallelJoinPlan.build(connectionsOf(ir), nodesOf(ir));
        String doneIf = plan.rewriteTarget("code_if", "join_code", null).orElse(null);
        String doneDef = plan.rewriteTarget("code_def", "join_code", null).orElse(null);
        assertThat(doneIf).isNotBlank();
        assertThat(doneDef)
                .as("if/default arms on one lane must share one _parallel_done")
                .isEqualTo(doneIf);

        Workflow workflow = assemble(ir).workflow();
        Map<String, List<String>> edges = readEdges(workflow);
        assertThat(edges.getOrDefault("code_def", List.of())).contains(doneDef);
        assertThat(edges.getOrDefault("code_if", List.of())).contains(doneIf);
        // core 0.1.17：普通 WorkflowSession 顶层 invoke 由 createWorkflowSession 新建空 state，
        // 节点 outputs 不回写传入 session；须用 WorkflowRuntimeSession 才复用 state（issue #203 语义），
        // 断言才能读到 join_code 的 outputs
        WorkflowRuntimeSession session =
                new WorkflowRuntimeSession("wf", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "go-default"), session, null);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        // Idle COMPLETED with no join invoke is the field failure mode (done waitForAll stuck).
        Object sessionState = session.state();
        assertThat(sessionState).isInstanceOf(WorkflowCommitState.class);
        if (sessionState instanceof WorkflowCommitState) {
            WorkflowCommitState commit = (WorkflowCommitState) sessionState;
            assertThat(commit.getOutputs("join_code"))
                    .as("default arm alone must release shared lane-done and run join")
                    .isNotNull();
        }
    }

    private static IrAssembleResult assemble(Map<String, Object> ir) {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://x", "k");
        return StudioIrSdk.loadResult(
                ir,
                IrAssembleContext.builder()
                        .workflowId(String.valueOf(ir.getOrDefault("workflowId", "wf")))
                        .modelMapping(mapping)
                        .build());
    }

    private static Map<String, Object> remittanceLikeIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "branch-into-parallel-join");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("components", remittanceComponents());
        ir.put("connections", remittanceConnections());
        return ir;
    }

    private static List<Map<String, Object>> remittanceComponents() {
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("start", "jiuwen.start", Map.of()));
        components.add(comp("lane_a", "jiuwen.code", codeReturning("lane", "a")));
        components.add(comp("branch", "jiuwen.branch", alwaysDefaultBranchConfigs()));
        components.add(comp("join_code", "jiuwen.code", codeReturning("marker", "join-ran")));
        components.add(
                comp("end", "jiuwen.end", Map.of("responseTemplate", "{{marker}}", "isStreamOut", false)));
        return components;
    }

    private static List<Map<String, Object>> remittanceConnections() {
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("start", "lane_a", "p1"));
        connections.add(edgeParallelSource("start", "branch", "p1"));
        connections.add(edgeJoin("lane_a", "join_code", "p1"));
        connections.add(edgeJoinBranch("branch", "join_code", "p1", "branch-default"));
        connections.add(edgeWithBranch("branch", "lane_a", "branch-if"));
        connections.add(simple("join_code", "end"));
        return connections;
    }

    /**
     * IR where if/default arms share one parallel lane into a code join.
     *
     * @return remittance-like IR with mutually exclusive branch arms
     */
    private static Map<String, Object> exclusiveArmsIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "exclusive-branch-arms-join");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("start", "jiuwen.start", Map.of()));
        components.add(comp("branch", "jiuwen.branch", alwaysDefaultBranchConfigs()));
        components.add(comp("code_if", "jiuwen.code", codeReturning("arm", "if")));
        components.add(comp("code_def", "jiuwen.code", codeReturning("arm", "def")));
        components.add(comp("lane_b", "jiuwen.code", codeReturning("lane", "b")));
        components.add(comp("join_code", "jiuwen.code", codeReturning("marker", "join-ran")));
        components.add(
                comp("end", "jiuwen.end", Map.of("responseTemplate", "{{marker}}", "isStreamOut", false)));
        ir.put("components", components);
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("start", "branch", "p1"));
        connections.add(edgeParallelSource("start", "lane_b", "p1"));
        connections.add(edgeWithBranch("branch", "code_if", "branch-if"));
        connections.add(edgeWithBranch("branch", "code_def", "branch-default"));
        connections.add(edgeJoin("code_if", "join_code", "p1"));
        connections.add(edgeJoin("code_def", "join_code", "p1"));
        connections.add(edgeJoin("lane_b", "join_code", "p1"));
        connections.add(simple("join_code", "end"));
        ir.put("connections", connections);
        return ir;
    }

    private static Map<String, Object> codeReturning(String field, String value) {
        return Map.of(
                "code",
                "def main(args):\n    return {'userFields': {'" + field + "': '" + value + "'}}");
    }

    private static Map<String, Object> alwaysDefaultBranchConfigs() {
        return Map.of(
                "branches",
                List.of(
                        Map.of("branchId", "branch-if", "boolExpression", "'take-if' == 'never'"),
                        Map.of("branchId", "branch-default", "isDefault", true)));
    }

    private static Map<String, Object> comp(String id, String type, Map<String, Object> configs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("configs", configs);
        if ("jiuwen.end".equals(type)) {
            n.put(
                    "inputs",
                    Map.of("userFields", Map.of("marker", "${join_code.userFields.marker}")));
        }
        return n;
    }

    private static Map<String, Object> simple(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edgeParallelSource(String from, String to, String parallelId) {
        return Map.of(
                "source", Map.of("componentId", from, "parallelBranchId", parallelId),
                "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edgeJoin(String from, String to, String parallelId) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to, "parallelBranchId", parallelId));
    }

    private static Map<String, Object> edgeJoinBranch(
            String from, String to, String parallelId, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        source.put("branchId", branchId);
        return Map.of(
                "source",
                source,
                "target",
                Map.of("componentId", to, "parallelBranchId", parallelId));
    }

    private static Map<String, Object> edgeWithBranch(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        source.put("branchId", branchId);
        return Map.of("source", source, "target", Map.of("componentId", to));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> connectionsOf(Map<String, Object> ir) {
        return (List<Map<String, Object>>) ir.get("connections");
    }

    private static Map<String, Map<String, Object>> nodesOf(Map<String, Object> ir) {
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> comps = (List<Map<String, Object>>) ir.get("components");
        for (Map<String, Object> c : comps) {
            nodes.put(String.valueOf(c.get("id")), c);
        }
        return nodes;
    }

    private static Map<String, List<String>> readEdges(Workflow workflow) throws Exception {
        return readSpec(workflow).getEdges();
    }

    private static WorkflowSpec readSpec(Workflow workflow) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        return internal.getConfig().getSpec();
    }
}
