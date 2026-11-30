/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowSpec;
import com.openjiuwen.core.workflow.component.ComponentAbility;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Mixed parallel-lane stream sentinel (Python {@code _LaneSentinelComponent} / TRANSFORM lane-done).
 *
 * @since 0.1.1
 */
class MixedLaneSentinelAssembleTest {
    @Test
    void sentinelComponentYieldsOneEmptyStreamFrame() {
        MixedLaneSentinelComponent sentinel = new MixedLaneSentinelComponent();
        assertThat(
                        sentinel.invoke(
                                Map.of(),
                                com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isEqualTo("");

        Iterator<Object> frames =
                sentinel.stream(
                        Map.of(),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        assertThat(frames.hasNext()).isTrue();
        assertThat(frames.next()).isEqualTo("");
        assertThat(frames.hasNext()).isFalse();
    }

    @Test
    void detectMixedLaneSentinelsMapsNonStreamTerminal() {
        ParallelJoinPlan plan = buildMixedPlan();
        Set<String> streamSources = Set.of("llm");
        Map<String, Map<String, Object>> streamDone =
                Map.of(
                        plan.rewriteTarget("llm", "join", null).orElseThrow(),
                        Map.of("userFields", Map.of("stream", "${llm}")));
        Map<String, String> sentinels =
                plan.detectMixedLaneSentinels(streamDone.keySet(), streamSources);
        assertThat(sentinels).containsKey("code");
        assertThat(sentinels.get("code")).startsWith("_lane_sentinel__");
        assertThat(sentinels).doesNotContainKey("llm");
    }

    @Test
    void detectReturnsEmptyWhenNoStreamDoneNodes() {
        ParallelJoinPlan plan = buildMixedPlan();
        assertThat(plan.detectMixedLaneSentinels(Set.of(), Set.of("llm"))).isEmpty();
        assertThat(plan.detectMixedLaneSentinels(null, Set.of("llm"))).isEmpty();
    }

    @Test
    void detectSkipsWhenAllLaneTerminalsAreStreamSources() {
        ParallelJoinPlan plan = buildAllStreamLanePlan();
        String done = plan.rewriteTarget("llm_a", "join", null).orElse(null);
        assertThat(done).isNotBlank();
        Map<String, String> sentinels =
                plan.detectMixedLaneSentinels(Set.of(done), Set.of("llm_a", "llm_b"));
        assertThat(sentinels).isEmpty();
    }

    @Test
    void assembleWiresSentinelBatchThenStreamToLaneDone() throws Exception {
        IrAssembleResult result = assemble(mixedLaneIr());

        Map<String, List<String>> edges = readEdges(result.workflow());
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, com.openjiuwen.core.workflow.NodeSpec> configs = readSpec(result.workflow()).getCompConfigs();

        String sentinel =
                streamEdges.keySet().stream()
                        .filter(id -> id.startsWith("_lane_sentinel__"))
                        .findFirst()
                        .orElse(null);
        assertThat(sentinel).as("sentinel should produce a stream edge into lane-done").isNotNull();

        assertThat(edges.getOrDefault("code", List.of()))
                .as("non-stream terminal → sentinel (batch)")
                .contains(sentinel);
        assertThat(edges.getOrDefault("code", List.of())).doesNotContain("join");

        List<String> doneTargets = streamEdges.get(sentinel);
        assertThat(doneTargets).as("sentinel → lane-done (stream)").isNotEmpty();
        String doneId = doneTargets.get(0);
        assertThat(streamEdges.getOrDefault("llm", List.of()))
                .as("stream LLM → lane-done (stream)")
                .contains(doneId);

        assertThat(configs.get(sentinel).getAbilities())
                .as("sentinel registered as STREAM")
                .contains(ComponentAbility.STREAM);
        assertThat(configs.get(doneId).getAbilities())
                .as("mixed stream lane-done registered as TRANSFORM")
                .contains(ComponentAbility.TRANSFORM);
    }

    @Test
    void batchOnlyParallelDoesNotInsertSentinel() throws Exception {
        IrAssembleResult result = assemble(batchOnlyParallelIr());
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, com.openjiuwen.core.workflow.NodeSpec> configs = readSpec(result.workflow()).getCompConfigs();

        assertThat(streamEdges.keySet())
                .noneMatch(id -> id.startsWith("_lane_sentinel__"));
        assertThat(configs.keySet())
                .noneMatch(id -> id.startsWith("_lane_sentinel__"));
        assertThat(configs.values())
                .flatExtracting(com.openjiuwen.core.workflow.NodeSpec::getAbilities)
                .doesNotContain(ComponentAbility.TRANSFORM);
    }

    @Test
    void allStreamLaneDoesNotInsertSentinel() throws Exception {
        IrAssembleResult result = assemble(allStreamLaneIr());
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, com.openjiuwen.core.workflow.NodeSpec> configs = readSpec(result.workflow()).getCompConfigs();

        assertThat(configs.keySet())
                .noneMatch(id -> id.startsWith("_lane_sentinel__"));
        // Still TRANSFORM lane-done when stream terminals feed join.
        assertThat(configs.values())
                .flatExtracting(com.openjiuwen.core.workflow.NodeSpec::getAbilities)
                .contains(ComponentAbility.TRANSFORM);
        assertThat(streamEdges.getOrDefault("llm_a", List.of())).isNotEmpty();
        assertThat(streamEdges.getOrDefault("llm_b", List.of())).isNotEmpty();
    }

    @Test
    void inferUnmarkedAggregationFanInBuildsJoin() {
        ParallelJoinPlan plan = ParallelJoinPlan.build(
                unmarkedAggregationConnections(), unmarkedAggregationNodes());
        assertThat(plan.joinTargets()).contains("agg");
        assertThat(plan.doneNodes()).hasSize(2);
        assertThat(plan.rewriteTarget("llm", "agg", null)).isPresent();
        assertThat(plan.rewriteTarget("react", "agg", null)).isPresent();
    }

    @Test
    void conditionalBranchFanIn_doesNotInferParallelJoin() {
        // E2 / Studio if-else → Aggregation: edges carry branchId, no parallelBranchId.
        // Must stay ordinary edges (Python ir_parallel_utils only keys off parallelBranchId).
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(simple("node_start", "node_branch"));
        connections.add(edgeWithBranchId("node_branch", "node_agent_a", "if"));
        connections.add(edgeWithBranchId("node_branch", "node_agent_b", "else"));
        connections.add(simple("node_agent_a", "node_agg"));
        connections.add(simple("node_agent_b", "node_agg"));
        connections.add(simple("node_agg", "node_end"));

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("node_start", Map.of("id", "node_start", "type", "jiuwen.start"));
        nodes.put("node_branch", Map.of("id", "node_branch", "type", "jiuwen.branch"));
        nodes.put("node_agent_a", Map.of("id", "node_agent_a", "type", "jiuwen.LLMReAct"));
        nodes.put("node_agent_b", Map.of("id", "node_agent_b", "type", "jiuwen.LLMReAct"));
        nodes.put("node_agg", Map.of("id", "node_agg", "type", "jiuwen.aggregation"));
        nodes.put(
                "node_end",
                Map.of(
                        "id",
                        "node_end",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));

        ParallelJoinPlan plan = ParallelJoinPlan.build(connections, nodes);
        assertThat(plan.joinTargets()).doesNotContain("node_agg");
        assertThat(plan.doneNodes())
                .as("conditional branch must not insert inferred _parallel_done__*")
                .isEmpty();
    }

    @Test
    void splitParallelBranchIds_splitsCommaJoinedStudioExport() {
        assertThat(ParallelJoinPlan.splitParallelBranchIds(null)).isEmpty();
        assertThat(ParallelJoinPlan.splitParallelBranchIds("")).isEmpty();
        assertThat(ParallelJoinPlan.splitParallelBranchIds("  ")).isEmpty();
        assertThat(ParallelJoinPlan.splitParallelBranchIds("ctnzkhsfbbkeamuj"))
                .containsExactly("ctnzkhsfbbkeamuj");
        assertThat(ParallelJoinPlan.splitParallelBranchIds("ctnzkhsfbbkeamuj,eybrokotkavhimtg"))
                .containsExactly("ctnzkhsfbbkeamuj", "eybrokotkavhimtg");
        assertThat(ParallelJoinPlan.splitParallelBranchIds(" a , b , a "))
                .containsExactly("a", "b");
    }

    @Test
    void nestedParallel_multiValueJoinMark_buildsLaneDone() {
        // Real Studio nested-parallel export: join edges carry "outer,inner".
        String outer = "ctnzkhsfbbkeamuj";
        String inner = "eybrokotkavhimtg";
        String joined = outer + "," + inner;

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("node_start", "node_lane_a", outer));
        connections.add(edgeParallelSource("node_start", "node_lane_b", outer));
        connections.add(edgeParallelSource("node_lane_a", "node_stream", inner));
        connections.add(edgeParallelSource("node_lane_a", "node_batch", inner));
        connections.add(edgeJoin("node_stream", "node_end", joined));
        connections.add(edgeJoin("node_batch", "node_end", joined));
        connections.add(edgeJoin("node_lane_b", "node_end", outer));

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("node_start", Map.of("id", "node_start", "type", "jiuwen.start"));
        nodes.put("node_lane_a", Map.of("id", "node_lane_a", "type", "jiuwen.message"));
        nodes.put("node_lane_b", Map.of("id", "node_lane_b", "type", "jiuwen.message"));
        nodes.put("node_stream", Map.of("id", "node_stream", "type", "jiuwen.LLMComponent"));
        nodes.put("node_batch", Map.of("id", "node_batch", "type", "jiuwen.code"));
        nodes.put(
                "node_end",
                Map.of(
                        "id",
                        "node_end",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));

        ParallelJoinPlan plan = ParallelJoinPlan.build(connections, nodes);
        assertThat(plan.joinTargets()).contains("node_end");
        assertThat(plan.doneNodes())
                .as("multi-value parallelBranchId must bind fork/join")
                .isNotEmpty();
        assertThat(plan.rewriteTarget("node_stream", "node_end", null)).isPresent();
        assertThat(plan.rewriteTarget("node_batch", "node_end", null)).isPresent();
        assertThat(plan.rewriteTarget("node_lane_b", "node_end", null)).isPresent();
    }

    @Test
    void nestedParallel_multiValueJoinMark_wiresMixedLaneSentinel() throws Exception {
        IrAssembleResult result = assemble(nestedMixedLaneMultiValueIr());
        Map<String, List<String>> edges = readEdges(result.workflow());
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, com.openjiuwen.core.workflow.NodeSpec> configs = readSpec(result.workflow()).getCompConfigs();

        assertThat(configs.keySet().stream().filter(id -> id.startsWith("_parallel_done__")))
                .as("nested multi-value export must register lane-done barriers")
                .isNotEmpty();
        assertThat(configs.keySet().stream().filter(id -> id.startsWith("_lane_sentinel__")))
                .as("lane_a has stream+batch terminals → mixed-lane sentinel")
                .isNotEmpty();

        assertThat(streamEdges.getOrDefault("node_stream", List.of()))
                .as("stream terminal keeps stream edge into lane-done")
                .isNotEmpty();
        String batchDoneOrSentinel = edges.getOrDefault("node_batch", List.of()).stream().findFirst().orElse("");
        assertThat(batchDoneOrSentinel)
                .as("batch terminal routes via sentinel or lane-done")
                .matches(id -> id.startsWith("_lane_sentinel__") || id.startsWith("_parallel_done__"));
    }

    @Test
    void inferUnmarkedAggregationWiresLaneDoneBarriers() throws Exception {
        // Real Studio agent-parallel shape: start fans to stream LLM + batch LLMReAct, both join
        // Aggregation, with no parallelBranchId. Separate lanes → no mixed-lane sentinel; still
        // need inferred fork/join so each terminal routes via _parallel_done__* into Aggregation.
        IrAssembleResult result = assemble(unmarkedAggregationMixedLaneIr());
        Map<String, List<String>> edges = readEdges(result.workflow());
        Map<String, List<String>> streamEdges = readStreamEdges(result.workflow());
        Map<String, com.openjiuwen.core.workflow.NodeSpec> configs = readSpec(result.workflow()).getCompConfigs();

        assertThat(edges.getOrDefault("llm", List.of())).doesNotContain("agg");
        assertThat(edges.getOrDefault("react", List.of())).doesNotContain("agg");

        // #406 M8 target gate: an aggregate join target is never a stream edge (oracle
        // _is_stream_connection — aggregate resolves $ref fields from io_state after batch
        // outputs commit; a stream edge would trigger COLLECT and skip that path). The stream
        // LLM's lane-done edge is therefore batch, same as the batch LLMReAct lane.
        String llmDone =
                edges.getOrDefault("llm", List.of()).stream()
                        .filter(id -> id.startsWith("_parallel_done__"))
                        .findFirst()
                        .orElse(null);
        assertThat(llmDone).as("stream LLM → lane-done (batch: aggregate join)").isNotNull();
        assertThat(streamEdges.getOrDefault("llm", List.of()))
                .as("aggregate join must not turn the LLM lane edge into a stream edge")
                .isEmpty();
        assertThat(edges.getOrDefault(llmDone, List.of())).contains("agg");

        String reactDone =
                edges.getOrDefault("react", List.of()).stream()
                        .filter(id -> id.startsWith("_parallel_done__"))
                        .findFirst()
                        .orElse(null);
        assertThat(reactDone).as("batch LLMReAct → lane-done (batch)").isNotNull();
        assertThat(edges.getOrDefault(reactDone, List.of())).contains("agg");

        assertThat(configs.keySet())
                .as("separate lanes do not need mixed-lane sentinel")
                .noneMatch(id -> id.startsWith("_lane_sentinel__"));
    }

    @Test
    void explicitParallelMarksStillWinOverInference() {
        // Same topology as unmarked corpus, but with Studio parallelBranchId — must not invent a
        // second inferred join.
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("start", "llm", "p1"));
        connections.add(edgeParallelSource("start", "react", "p1"));
        connections.add(edgeJoin("llm", "agg", "p1"));
        connections.add(edgeJoin("react", "agg", "p1"));
        ParallelJoinPlan plan = ParallelJoinPlan.build(connections, unmarkedAggregationNodes());
        assertThat(plan.joinSpecs()).hasSize(1);
        assertThat(plan.joinSpecs().iterator().next().parallelId()).isEqualTo("p1");
    }

    @Test
    void inferUnmarkedAggregationPicksStableNonStartForkByComponentId() {
        // Two non-start forks both cover Aggregation; selection must not depend on HashMap order.
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(simple("fork_z", "llm"));
        connections.add(simple("fork_z", "react"));
        connections.add(simple("fork_a", "llm"));
        connections.add(simple("fork_a", "react"));
        connections.add(simple("llm", "agg"));
        connections.add(simple("react", "agg"));
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("fork_z", Map.of("id", "fork_z", "type", "jiuwen.LLMComponent"));
        nodes.put("fork_a", Map.of("id", "fork_a", "type", "jiuwen.LLMComponent"));
        nodes.put("llm", Map.of("id", "llm", "type", "jiuwen.LLMComponent"));
        nodes.put("react", Map.of("id", "react", "type", "jiuwen.LLMReAct"));
        nodes.put("agg", Map.of("id", "agg", "type", "jiuwen.aggregation"));

        ParallelJoinPlan plan = ParallelJoinPlan.build(connections, nodes);
        assertThat(plan.joinTargets()).contains("agg");
        assertThat(plan.joinSpecs()).hasSize(1);
        assertThat(plan.joinSpecs().iterator().next().forkSource())
                .as("covering forks sorted by component id: fork_a before fork_z")
                .isEqualTo("fork_a");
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

    private static ParallelJoinPlan buildMixedPlan() {
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("fork", "left", "p1"));
        connections.add(edgeParallelSource("fork", "right", "p1"));
        connections.add(simple("left", "llm"));
        connections.add(simple("left", "code"));
        connections.add(edgeJoin("llm", "join", "p1"));
        connections.add(edgeJoin("code", "join", "p1"));
        connections.add(edgeJoin("right", "join", "p1"));

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("fork", Map.of("id", "fork", "type", "jiuwen.start"));
        nodes.put("left", Map.of("id", "left", "type", "jiuwen.message"));
        nodes.put("right", Map.of("id", "right", "type", "jiuwen.message"));
        nodes.put("llm", Map.of("id", "llm", "type", "jiuwen.LLMComponent"));
        nodes.put("code", Map.of("id", "code", "type", "jiuwen.code"));
        nodes.put(
                "join",
                Map.of(
                        "id",
                        "join",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));
        return ParallelJoinPlan.build(connections, nodes);
    }

    private static ParallelJoinPlan buildAllStreamLanePlan() {
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("fork", "left", "p1"));
        connections.add(edgeParallelSource("fork", "right", "p1"));
        connections.add(simple("left", "llm_a"));
        connections.add(simple("left", "llm_b"));
        connections.add(edgeJoin("llm_a", "join", "p1"));
        connections.add(edgeJoin("llm_b", "join", "p1"));
        connections.add(edgeJoin("right", "join", "p1"));

        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("fork", Map.of("id", "fork", "type", "jiuwen.start"));
        nodes.put("left", Map.of("id", "left", "type", "jiuwen.message"));
        nodes.put("right", Map.of("id", "right", "type", "jiuwen.message"));
        nodes.put("llm_a", Map.of("id", "llm_a", "type", "jiuwen.LLMComponent"));
        nodes.put("llm_b", Map.of("id", "llm_b", "type", "jiuwen.LLMComponent"));
        nodes.put(
                "join",
                Map.of(
                        "id",
                        "join",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));
        return ParallelJoinPlan.build(connections, nodes);
    }

    private static Map<String, Object> mixedLaneIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "mixed-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("fork", "jiuwen.start", Map.of()));
        components.add(comp("left", "jiuwen.message", Map.of("template", "L")));
        components.add(comp("right", "jiuwen.message", Map.of("template", "R")));
        components.add(
                comp(
                        "llm",
                        "jiuwen.LLMComponent",
                        Map.of(
                                "stream",
                                true,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(comp("code", "jiuwen.code", Map.of("code", "def main(args): return {}")));
        components.add(comp("join", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true)));
        ir.put("components", components);

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("fork", "left", "p1"));
        connections.add(edgeParallelSource("fork", "right", "p1"));
        connections.add(simple("left", "llm"));
        connections.add(simple("left", "code"));
        connections.add(edgeJoin("llm", "join", "p1"));
        connections.add(edgeJoin("code", "join", "p1"));
        connections.add(edgeJoin("right", "join", "p1"));
        ir.put("connections", connections);
        return ir;
    }

    private static Map<String, Object> batchOnlyParallelIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "batch-parallel-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("fork", "jiuwen.start", Map.of()));
        components.add(comp("lane_a", "jiuwen.message", Map.of("template", "A")));
        components.add(comp("lane_b", "jiuwen.message", Map.of("template", "B")));
        components.add(comp("join", "jiuwen.end", Map.of("responseTemplate", "{{answer}}")));
        ir.put("components", components);

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("fork", "lane_a", "p1"));
        connections.add(edgeParallelSource("fork", "lane_b", "p1"));
        connections.add(edgeJoin("lane_a", "join", "p1"));
        connections.add(edgeJoin("lane_b", "join", "p1"));
        ir.put("connections", connections);
        return ir;
    }

    private static Map<String, Object> allStreamLaneIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "all-stream-lane-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("fork", "jiuwen.start", Map.of()));
        components.add(comp("left", "jiuwen.message", Map.of("template", "L")));
        components.add(comp("right", "jiuwen.message", Map.of("template", "R")));
        components.add(
                comp(
                        "llm_a",
                        "jiuwen.LLMComponent",
                        Map.of(
                                "stream",
                                true,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(
                comp(
                        "llm_b",
                        "jiuwen.LLMComponent",
                        Map.of(
                                "stream",
                                true,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(comp("join", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true)));
        ir.put("components", components);

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("fork", "left", "p1"));
        connections.add(edgeParallelSource("fork", "right", "p1"));
        connections.add(simple("left", "llm_a"));
        connections.add(simple("left", "llm_b"));
        connections.add(edgeJoin("llm_a", "join", "p1"));
        connections.add(edgeJoin("llm_b", "join", "p1"));
        connections.add(edgeJoin("right", "join", "p1"));
        ir.put("connections", connections);
        return ir;
    }

    /**
     * Real Studio nested-parallel + mixed-lane shape: join edges use comma-joined parallel ids.
     *
     * @return IR map for assemble
     */
    private static Map<String, Object> nestedMixedLaneMultiValueIr() {
        String outer = "ctnzkhsfbbkeamuj";
        String inner = "eybrokotkavhimtg";
        String joined = outer + "," + inner;

        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "feat031-mixedlane-parallel-nested");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("node_start", "jiuwen.start", Map.of()));
        components.add(comp("node_lane_a", "jiuwen.message", Map.of("template", "A")));
        components.add(comp("node_lane_b", "jiuwen.message", Map.of("template", "B")));
        components.add(
                comp(
                        "node_stream",
                        "jiuwen.LLMComponent",
                        Map.of(
                                "stream",
                                true,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(comp("node_batch", "jiuwen.code", Map.of("code", "def main(args): return {}")));
        components.add(comp("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true)));
        ir.put("components", components);

        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(edgeParallelSource("node_start", "node_lane_a", outer));
        connections.add(edgeParallelSource("node_start", "node_lane_b", outer));
        connections.add(edgeParallelSource("node_lane_a", "node_stream", inner));
        connections.add(edgeParallelSource("node_lane_a", "node_batch", inner));
        connections.add(edgeJoin("node_stream", "node_end", joined));
        connections.add(edgeJoin("node_batch", "node_end", joined));
        connections.add(edgeJoin("node_lane_b", "node_end", outer));
        ir.put("connections", connections);
        return ir;
    }

    /**
     * Real Studio export shape: no parallelBranchId; start fans out into Aggregation.
     *
     * @return connection list for unmarked Aggregation fan-in IR
     */
    private static List<Map<String, Object>> unmarkedAggregationConnections() {
        List<Map<String, Object>> connections = new ArrayList<>();
        connections.add(simple("start", "llm"));
        connections.add(simple("start", "react"));
        connections.add(simple("llm", "agg"));
        connections.add(simple("react", "agg"));
        connections.add(simple("agg", "end"));
        return connections;
    }

    private static Map<String, Map<String, Object>> unmarkedAggregationNodes() {
        Map<String, Map<String, Object>> nodes = new LinkedHashMap<>();
        nodes.put("start", Map.of("id", "start", "type", "jiuwen.start"));
        nodes.put("llm", Map.of("id", "llm", "type", "jiuwen.LLMComponent"));
        nodes.put("react", Map.of("id", "react", "type", "jiuwen.LLMReAct"));
        nodes.put("agg", Map.of("id", "agg", "type", "jiuwen.aggregation"));
        nodes.put(
                "end",
                Map.of(
                        "id",
                        "end",
                        "type",
                        "jiuwen.end",
                        "configs",
                        Map.of("responseTemplate", "{{answer}}")));
        return nodes;
    }

    private static Map<String, Object> unmarkedAggregationMixedLaneIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "studio-unmarked-parallel-wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        List<Map<String, Object>> components = new ArrayList<>();
        components.add(comp("start", "jiuwen.start", Map.of()));
        components.add(
                comp(
                        "llm",
                        "jiuwen.LLMComponent",
                        Map.of(
                                "stream",
                                true,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(
                comp(
                        "react",
                        "jiuwen.LLMReAct",
                        Map.of(
                                "systemPrompt",
                                "x",
                                "maxIteration",
                                1,
                                "model",
                                Map.of("modelName", "m1", "modelType", "openai"))));
        components.add(comp("agg", "jiuwen.aggregation", Map.of("mode", "append")));
        components.add(comp("end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}", "isStreamOut", true)));
        ir.put("components", components);
        ir.put("connections", unmarkedAggregationConnections());
        return ir;
    }

    private static Map<String, Object> comp(String id, String type, Map<String, Object> configs) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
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

    private static Map<String, Object> simple(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static Map<String, Object> edgeWithBranchId(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        source.put("branchId", branchId);
        return Map.of("source", source, "target", Map.of("componentId", to));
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

    private static Map<String, List<String>> readEdges(Workflow workflow) throws Exception {
        return readSpec(workflow).getEdges();
    }

    private static Map<String, List<String>> readStreamEdges(Workflow workflow) throws Exception {
        return readSpec(workflow).getStreamEdges();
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
