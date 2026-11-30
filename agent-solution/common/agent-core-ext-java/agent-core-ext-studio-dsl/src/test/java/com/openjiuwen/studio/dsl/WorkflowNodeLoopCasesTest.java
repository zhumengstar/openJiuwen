/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.graph.Executable;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.component.loop.LoopGroup;
import com.openjiuwen.studio.dsl.adapter.control.StudioLoopGroupAssembler;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.ir.IrAssembleContext;
import com.openjiuwen.studio.dsl.ir.StudioIrSdk;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.testsupport.AssemblyTestSupport;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Java port of {@code test_loop_component.py} — node-level LoopNodeHandler + loopBody.
 *
 * @since 2026-08-25
 */

class WorkflowNodeLoopCasesTest {
    /** Workflow id shared by the IR-level loop cases. */
    private static final String LOOP_IR_WORKFLOW_ID = "wf-loop-cases";

@SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    private static Map<String, Object> bodyMsgThenIncrement() {
        return Map.of(
                "loopBody",
                List.of(
                        Map.of(
                                "id",
                                "msg",
                                "type",
                                "jiuwen.message",
                                "configs",
                                Map.of("template", "round_{{total}}")),
                        Map.of(
                                "id",
                                "upd",
                                "type",
                                "jiuwen.setVariable",
                                "configs",
                                Map.of(
                                        "variableMapping",
                                        Map.of("total", 0),
                                        "operatorMapping",
                                        Map.of("total", "increment")))),
                "output_schema",
                Map.of("text", "result", "total", "total"));
    }

    @Test
    void numberLoop_collectsRoundsAndTotals() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>(bodyMsgThenIncrement());
        cfg.put("loop_type", "number");
        cfg.put("loop_number", 3);
        cfg.put("intermediate_var", Map.of("total", 0));

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("loopCount")).isEqualTo(3);
        assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1", "round_2"));
        assertThat(fields.get("total")).isEqualTo(List.of(1L, 2L, 3L));
    }

    @Test
    void arrayLoop_processesEachItem() {
        ComponentExecutable exec = AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", Map.of(
                                "loop_type",
                                "array",
                                "loop_array",
                                Map.of("item", List.of("Beijing", "Shanghai", "Guangzhou")),
                                "loopBody",
                                List.of(Map.of(
                                        "id",
                                        "body",
                                        "type",
                                        "jiuwen.message",
                                        "configs",
                                        Map.of("template", "hello_{{item}}"))),
                                "output_schema",
                                Map.of("text", "result")), NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("text"))
                .isEqualTo(List.of("hello_Beijing", "hello_Shanghai", "hello_Guangzhou"));
        assertThat(fields.get("loopCount")).isEqualTo(3);
    }

    /**
     * Studio export form: loop list arrives as node input {@code arrLoopVar} (not
     * {@code configs.loop_array}); body reads {@code ${node_loop.arrLoopVar.item}}.
     */
    @Test
    void arrayLoop_studioExportArrLoopVar_processesEachItem() {
        var body = List.of(
                new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                        "body",
                        new StudioLoopGroupAssembler.LoopBodyChild(
                                FlowMessageNode.fromConfigs("body", Map.of("template", "hello_{{item}}")),
                                Map.of("item", "${node_loop.arrLoopVar.item}"))));
        ComponentExecutable exec =
                AssemblyTestSupport.loopNode(
                        "node_loop",
                        Map.of(
                                "loopType",
                                "array",
                                "output_schema",
                                Map.of("text", "result")),
                        body,
                        NodeBuildContext.defaults("wf"));
        Map<String, Object> fields =
                uf(
                        exec.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(),
                                        "arrLoopVar",
                                        List.of("Beijing", "Shanghai", "Guangzhou")),
                                mock(NodeSessionApi.class),
                                null));
        assertThat(fields.get("text"))
                .isEqualTo(List.of("hello_Beijing", "hello_Shanghai", "hello_Guangzhou"));
        assertThat(fields.get("loopCount")).isEqualTo(3);
    }

    /**
     * Real Studio export body inputs keep the {@code userFields.query} envelope (SIT e3b).
     * Adapter must not re-wrap that envelope or {@code {{query}}} stays unresolved.
     */
    @Test
    void arrayLoop_studioExportNestedUserFieldsQuery_bindsCurrentItem() {
        var body = List.of(
                new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                        "node_llm2",
                        new StudioLoopGroupAssembler.LoopBodyChild(
                                FlowMessageNode.fromConfigs(
                                        "node_llm2", Map.of("template", "Q:{{query}}")),
                                Map.of(
                                        "userFields",
                                        Map.of("query", "${node_loop.arrLoopVar.item}")))));
        ComponentExecutable exec =
                AssemblyTestSupport.loopNode(
                        "node_loop",
                        Map.of(
                                "loopType",
                                "array",
                                "output_schema",
                                Map.of("text", "result")),
                        body,
                        NodeBuildContext.defaults("wf"));
        Map<String, Object> fields =
                uf(
                        exec.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(),
                                        "arrLoopVar",
                                        List.of("q1", "q2", "q3")),
                                mock(NodeSessionApi.class),
                                null));
        assertThat(fields.get("text")).isEqualTo(List.of("Q:q1", "Q:q2", "Q:q3"));
        assertThat(fields.get("loopCount")).isEqualTo(3);
    }

    @Test
    void buildLoopInputs_mapsStudioArrLoopVarToLoopArray() {
        Map<String, Object> inputs =
                StudioLoopGroupAssembler.buildLoopInputs(
                        Map.of("loopType", "array"),
                        Map.of(),
                        Map.of("userFields", Map.of(), "arrLoopVar", List.of("a", "b")));
        assertThat(inputs.get("loop_type")).isEqualTo("array");
        assertThat(inputs.get("loop_array"))
                .isEqualTo(Map.of("arrLoopVar.item", List.of("a", "b")));
    }

    @Test
    void buildLoopInputs_mapsStudioNumLoopVarToLoopNumber() {
        Map<String, Object> inputs =
                StudioLoopGroupAssembler.buildLoopInputs(
                        Map.of("loopType", "number"),
                        Map.of(),
                        Map.of("numLoopVar", 4));
        assertThat(inputs.get("loop_type")).isEqualTo("number");
        assertThat(inputs.get("loop_number")).isEqualTo(4);
    }

    @Test
    void buildLoopInputs_mapsStudioIrLoopTypesToCore() {
        assertThat(
                        StudioLoopGroupAssembler.buildLoopInputs(
                                        Map.of("loopType", "numLoop"), Map.of(), Map.of("numLoopVar", 2))
                                .get("loop_type"))
                .isEqualTo("number");
        assertThat(
                        StudioLoopGroupAssembler.buildLoopInputs(
                                        Map.of("loopType", "arrayLoop"),
                                        Map.of(),
                                        Map.of("arrLoopVar", List.of("a")))
                                .get("loop_type"))
                .isEqualTo("array");
        assertThat(
                        StudioLoopGroupAssembler.buildLoopInputs(
                                        Map.of("loopType", "infiniteLoop"), Map.of(), Map.of())
                                .get("loop_type"))
                .isEqualTo("always_true");
    }

    @Test
    void mapLoopType_passesThroughCoreValues() {
        assertThat(StudioLoopGroupAssembler.mapLoopType("number")).isEqualTo("number");
        assertThat(StudioLoopGroupAssembler.mapLoopType("array")).isEqualTo("array");
        assertThat(StudioLoopGroupAssembler.mapLoopType("always_true")).isEqualTo("always_true");
        assertThat(StudioLoopGroupAssembler.mapLoopType("expression")).isEqualTo("expression");
        assertThat(StudioLoopGroupAssembler.mapLoopType("")).isEmpty();
        assertThat(StudioLoopGroupAssembler.mapLoopType(null)).isEmpty();
    }

    @Test
    void numLoop_studioIrLoopType_executesNumberLoop() {
        ComponentExecutable exec =
                AssemblyTestSupport.loopNode(
                        "node_loop",
                        Map.of(
                                "loopType",
                                "numLoop",
                                "output_schema",
                                Map.of("text", "result")),
                        List.of(
                                new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                                        "body",
                                        new StudioLoopGroupAssembler.LoopBodyChild(
                                                FlowMessageNode.fromConfigs(
                                                        "body", Map.of("template", "round_{{index}}")),
                                                Map.of("index", "${node_loop.index}")))),
                        NodeBuildContext.defaults("wf"));
        Map<String, Object> fields =
                uf(
                        exec.invoke(
                                Map.of("userFields", Map.of(), "numLoopVar", 3),
                                mock(NodeSessionApi.class),
                                null));
        assertThat(fields.get("loopCount")).isEqualTo(3);
        assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1", "round_2"));
    }

    @Test
    void arrayLoop_studioIrLoopType_processesEachItem() {
        ComponentExecutable exec =
                AssemblyTestSupport.loopNode(
                        "node_loop",
                        Map.of(
                                "loopType",
                                "arrayLoop",
                                "output_schema",
                                Map.of("text", "result")),
                        List.of(
                                new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                                        "body",
                                        new StudioLoopGroupAssembler.LoopBodyChild(
                                                FlowMessageNode.fromConfigs(
                                                        "body", Map.of("template", "hello_{{item}}")),
                                                Map.of("item", "${node_loop.arrLoopVar.item}")))),
                        NodeBuildContext.defaults("wf"));
        Map<String, Object> fields =
                uf(
                        exec.invoke(
                                Map.of(
                                        "userFields",
                                        Map.of(),
                                        "arrLoopVar",
                                        List.of("Beijing", "Shanghai")),
                                mock(NodeSessionApi.class),
                                null));
        assertThat(fields.get("text")).isEqualTo(List.of("hello_Beijing", "hello_Shanghai"));
        assertThat(fields.get("loopCount")).isEqualTo(2);
    }

    @Test
    void loopBreak_stopsBeforeMaxIterations() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>(bodyMsgThenIncrement());
        cfg.put("loop_number", 10);
        cfg.put("intermediate_var", Map.of("total", 0));
        cfg.put("breakCondition", Map.of("variable", "total", "operator", "gte", "value", 3));

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1", "round_2"));
        assertThat(fields.get("loopCount")).isEqualTo(3);
    }

    @Test
    void intermediateVar_seedsCrossIterationState() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>(bodyMsgThenIncrement());
        cfg.put("loop_number", 3);
        cfg.put("intermediate_var", Map.of("total", 10));

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("text")).isEqualTo(List.of("round_10", "round_11", "round_12"));
        assertThat(fields.get("total")).isEqualTo(List.of(11L, 12L, 13L));
    }

    @Test
    void outputCollection_listsPerSchemaKey() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>(bodyMsgThenIncrement());
        cfg.put("maxIterations", 3);
        cfg.put("intermediate_var", Map.of("total", 0));

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1", "round_2"));
        assertThat(fields.get("total")).isEqualTo(List.of(1L, 2L, 3L));
    }

    // core 0.1.17 分叉一（agent-core-java issue #203）已由 RuntimeSessionBridge 适配：
    // loop 会话经桥活共享 caller bucket，${_request} 的 global 写 commit 回 caller。
    @Test
    void requestPrefix_writesGlobalState() {
        // Python test_set_variable_with_request_prefix — ${_request.xxx} → global_state["_REQUEST"]
        Map<String, Object> cfg = buildRequestPrefixLoopConfig();
        NodeSessionApi session = createLoopNodeSession();

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), session, null));
        assertThat(fields.get("text")).isEqualTo(List.of("round_0", "round_1"));
        Object req = session.getGlobalState("_REQUEST");
        if (req == null) {
            req = session.getGlobalState("_request");
        }
        assertThat(req).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> reqMap = (Map<String, Object>) req;
        assertThat(reqMap.get("global_counter")).isNotNull();
    }

    private static Map<String, Object> buildRequestPrefixLoopConfig() {
        Map<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("loop_type", "number");
        cfg.put("loop_number", 2);
        cfg.put("intermediate_var", Map.of("total", 0));
        cfg.put(
                "loopBody",
                List.of(
                        Map.of(
                                "id",
                                "msg",
                                "type",
                                "jiuwen.message",
                                "configs",
                                Map.of("template", "round_{{total}}")),
                        Map.of(
                                "id",
                                "upd",
                                "type",
                                "jiuwen.setVariable",
                                "configs",
                                Map.of(
                                        "variableMapping",
                                        Map.of("total", 0),
                                        "operatorMapping",
                                        Map.of("total", "increment"))),
                        Map.of(
                                "id",
                                "req",
                                "type",
                                "jiuwen.setVariable",
                                "configs",
                                Map.of("variableMapping", Map.of("${_request.global_counter}", "${total}")))));
        cfg.put("output_schema", Map.of("text", "result", "total", "total"));
        return cfg;
    }

    private static NodeSessionApi createLoopNodeSession() {
        com.openjiuwen.core.session.state.WorkflowCommitState state =
                com.openjiuwen.core.session.state.InMemoryState.create();
        com.openjiuwen.core.session.internal.WorkflowSession wf =
                new com.openjiuwen.core.session.internal.WorkflowSession("wf", null, null, state, null);
        return new NodeSessionApi(new com.openjiuwen.core.session.internal.NodeSession(wf, "loop_node"));
    }

    @Test
    void explicitConnections_buildLoopGroupGraph() {
        // Same topology as Python LoopGroup: start/end/connections
        Map<String, Object> cfg = new java.util.LinkedHashMap<>();
        cfg.put("loop_number", 2);
        cfg.put("intermediate_var", Map.of("total", 0));
        cfg.put("startNodes", List.of("msg"));
        cfg.put("endNodes", List.of("upd"));
        cfg.put("connections", List.of(Map.of("from", "msg", "to", "upd")));
        cfg.put(
                "loopBody",
                List.of(
                        Map.of(
                                "id",
                                "msg",
                                "type",
                                "jiuwen.message",
                                "configs",
                                Map.of("template", "n{{total}}")),
                        Map.of(
                                "id",
                                "upd",
                                "type",
                                "jiuwen.setVariable",
                                "configs",
                                Map.of(
                                        "variableMapping",
                                        Map.of("total", 0),
                                        "operatorMapping",
                                        Map.of("total", "increment")))));
        cfg.put("output_schema", Map.of("text", "result", "total", "total"));

        ComponentExecutable exec =
                AssemblyTestSupport.loopNodeWithLegacyBody("loop_node", cfg, NodeBuildContext.defaults("wf"));
        Map<String, Object> fields = uf(exec.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("loopCount")).isEqualTo(2);
        assertThat(fields.get("text")).isEqualTo(List.of("n0", "n1"));
        assertThat(fields.get("total")).isEqualTo(List.of(1L, 2L));
    }

    /**
     * M15 — node-level {@code outputs} drives the loop output mapping (Python {@code IRConverter}:
     * {@code output_schema = _convert_schema(node.get("outputs"))}).
     *
     * <p>{@code loopBody} lists the referenced {@code body_1} first and {@code body_2} last, and
     * neither is named {@code msg}/{@code body}: the legacy name/last-node heuristic would map onto
     * {@code body_2}, so only the declaration can produce {@code body_1.result}.
     */
    @Test
    void declaredOutputs_driveLoopOutputMapping_overBodyNodeHeuristics() {
        FlowLoopNode loop = loopNodeFromIr(declaredOutputsIr(Map.of("result", "${body_1.result}")), "node_loop");

        assertThat(loop.assembledLoop().outputSchema())
                .as("declared refs pass through untouched — no name guessing")
                .containsExactly(Map.entry("result", "${body_1.result}"));
        assertThat(loop.assembledLoop().declaredOutputs()).isTrue();

        Map<String, Object> fields =
                uf(loop.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("result"))
                .as("declared result → ${body_1.result}, not the last body node")
                .isEqualTo(List.of("s0", "s1"));
    }

    /**
     * M15 — Studio's own single-brace {@code {path}} refs in a declaration are normalized to core
     * {@code ${path}} refs (Python {@code _convert_string_schema}).
     */
    @Test
    void declaredOutputs_normalizeStudioBraceRefs() {
        FlowLoopNode loop = loopNodeFromIr(declaredOutputsIr(Map.of("result", "{body_1.result}")), "node_loop");

        assertThat(loop.assembledLoop().outputSchema())
                .containsExactly(Map.entry("result", "${body_1.result}"));

        Map<String, Object> fields =
                uf(loop.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("result")).isEqualTo(List.of("s0", "s1"));
    }

    /**
     * #447 — Studio 真实导出的节点级 outputs 信封形态
     * （{@code {"userFields":{"result":"${body_1.result}"}}}）：core 按 schema 聚合出
     * {@code {userFields: {result: [...]}}}，节点输出须展平为单包（{@code userFields.result} =
     * 聚合列表），下游 {@code ${node_loop.userFields.result}} 才可解析。修复前整体写入形成
     * {@code userFields.userFields.result} 双包，循环聚合结果静默丢失（End 保留字面量）。
     */
    @Test
    void declaredOutputs_userFieldsEnvelopeFlattensIntoNodeUserFields() {
        FlowLoopNode loop = loopNodeFromIr(
                declaredOutputsIr(Map.of("userFields", Map.of("result", "${body_1.result}"))),
                "node_loop");

        assertThat(loop.assembledLoop().declaredOutputs()).isTrue();

        Map<String, Object> fields =
                uf(loop.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("result"))
                .as("#447: 信封展平为单包 —— 下游 ${node_loop.userFields.result} 可解析聚合列表")
                .isEqualTo(List.of("s0", "s1"));
        assertThat(fields)
                .as("#447: 不得残留内层 userFields 双包")
                .doesNotContainKey("userFields");
    }

    /**
     * #447 后续（测试侧 pr819f 复核暴露）：声明引用为**真实 Studio 形态**
     * {@code ${body_1.userFields.raw_output}}（带 userFields 前缀，指向 LLM 型 body 子节点的
     * 信封输出）。Loop body adapter 此前把子节点输出的 {@code userFields} 信封拆开，导致 core
     * 聚合按 {@code userFields.raw_output} 取值恒为 null（E17 观测 {@code [null, null]}）。
     *
     * <p>组件层构造：body executable 返回真实 LLM 同型的信封
     * {@code {userFields: {raw_output: ...}}}（message 等节点的输出为平铺，不构成该形态）。</p>
     */
    @Test
    void declaredOutputs_envelopeRefIntoBodyUserFields() {
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        com.openjiuwen.core.workflow.ComponentExecutable body =
                new com.openjiuwen.core.workflow.ComponentExecutable() {
                    @Override
                    @SuppressWarnings("rawtypes")
                    public Object invoke(Object inputs, NodeSessionApi session,
                            com.openjiuwen.core.context.ModelContext context) {
                        return Map.of("userFields",
                                Map.of("raw_output", "canary-" + calls.incrementAndGet()));
                    }
                };
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("loopType", "number");
        configs.put("preDefinedFields",
                Map.of("inputs", List.of(Map.of("id", "numLoopVar", "value", 2))));
        Object declaredOutputs =
                Map.of("userFields", Map.of("result", "${body_1.userFields.raw_output}"));
        com.openjiuwen.studio.dsl.exec.NodeBuildContext ctx =
                com.openjiuwen.studio.dsl.exec.NodeBuildContext.defaults("wf-loop-envelope");
        StudioLoopGroupAssembler.AssembledLoop assembled = StudioLoopGroupAssembler.assemble(
                "node_loop",
                configs,
                List.of(new StudioLoopGroupAssembler.OrderedLoopBodyChild(
                        "body_1", new StudioLoopGroupAssembler.LoopBodyChild(body))),
                new StudioLoopGroupAssembler.LoopAssemblyInputs(
                        ctx, new java.util.concurrent.atomic.AtomicReference<>(new LinkedHashMap<>()),
                        declaredOutputs));
        FlowLoopNode loop = new FlowLoopNode("node_loop", configs, assembled, ctx);

        Map<String, Object> fields =
                uf(loop.invoke(Map.of("userFields", Map.of()), mock(NodeSessionApi.class), null));
        assertThat(fields.get("result"))
                .as("真实 Studio 形态 ${body_1.userFields.raw_output} 聚合每轮值（非 [null, null]）")
                .isEqualTo(List.of("canary-1", "canary-2"));
    }

    /**
     * M15 backward compatibility — without a node-level {@code outputs} declaration the legacy
     * {@code configs.output_schema} name heuristics stay in force.
     */
    @Test
    void withoutDeclaredOutputs_legacyConfigsSchemaHeuristicsStillApply() {
        FlowLoopNode loop = loopNodeFromIr(legacyConfigsSchemaIr(), "node_loop");

        assertThat(loop.assembledLoop().declaredOutputs()).isFalse();
        assertThat(loop.assembledLoop().outputSchema())
                .as("legacy form keeps guessing the last body node")
                .containsExactly(Map.entry("text", "${body_2.result}"));
    }

    /**
     * M28 — a {@code jiuwen.start} typed body node that is not the first {@code loopBody} entry
     * decides the loop start (Python {@code ir_converter.py}:2316-2320).
     */
    @Test
    void loopStartNode_fromStartTypedBodyNode_notFirstBodyEntry() {
        LoopGroup group = loopGroupOf(startTypedBodyIr(), "node_loop");

        assertThat(startNodesOf(group)).containsExactly("body_start");
        assertThat(endNodesOf(group))
                .as("no jiuwen.end body node, no virtual endpoint → last body entry")
                .containsExactly("body_msg2");
    }

    /**
     * M28 — virtual {@code {loopId}_input} / {@code {loopId}_output} endpoint connections decide
     * start/end when the body has neither typed endpoints nor {@code configs.startNodes}.
     */
    @Test
    void loopStartEnd_fromVirtualEndpointConnections() {
        LoopGroup group = loopGroupOf(virtualEndpointIr(), "node_loop");

        assertThat(startNodesOf(group)).containsExactly("body_b");
        assertThat(endNodesOf(group)).containsExactly("body_a");
    }

    /**
     * M28 — explicit {@code configs.startNodes}/{@code endNodes} (legacy Studio export form) keep
     * precedence over both auto-detected sources: the body holds a {@code jiuwen.start} node and the
     * top level carries a virtual {@code {loopId}_input} edge, yet the declared ids win.
     */
    @Test
    void explicitConfigsStartEndNodes_winOverDerivedSources() {
        LoopGroup group = loopGroupOf(explicitStartEndIr(), "node_loop");

        assertThat(startNodesOf(group)).containsExactly("body_a");
        assertThat(endNodesOf(group)).containsExactly("body_b");
    }

    /**
     * IR declaring {@code configs.startNodes}/{@code endNodes} while the body also holds a
     * {@code jiuwen.start} node and the top level carries virtual endpoint connections.
     *
     * @return IR map
     */
    private static Map<String, Object> explicitStartEndIr() {
        Map<String, Object> loopConfigs = new LinkedHashMap<>();
        loopConfigs.put("loopType", "number");
        loopConfigs.put("loopBody", List.of("body_a", "body_start", "body_b"));
        loopConfigs.put("startNodes", List.of("body_a"));
        loopConfigs.put("endNodes", List.of("body_b"));
        return loopIr(
                List.of(
                        irNode("body_a", "jiuwen.message", Map.of("template", "a{{index}}"), Map.of()),
                        irNode("body_start", "jiuwen.start", Map.of(), Map.of()),
                        irNode("body_b", "jiuwen.message", Map.of("template", "b{{index}}"), Map.of())),
                loopConfigs,
                Map.of(),
                List.of(irEdge("node_loop_input", "body_b")));
    }

    /**
     * IR: {@code node_start → node_loop(body_1, body_2) → node_end} with a node-level
     * {@code outputs} declaration on the loop node.
     *
     * @param loopOutputs loop node-level {@code outputs} declaration
     * @return IR map
     */
    private static Map<String, Object> declaredOutputsIr(Object loopOutputs) {
        Map<String, Object> loopConfigs = new LinkedHashMap<>();
        loopConfigs.put("loopType", "number");
        loopConfigs.put("loopBody", List.of("body_1", "body_2"));
        loopConfigs.put(
                "preDefinedFields",
                Map.of("inputs", List.of(Map.of("id", "numLoopVar", "value", 2))));
        return loopIr(
                List.of(
                        irNode("body_1", "jiuwen.message", Map.of("template", "s{{index}}"), Map.of()),
                        irNode("body_2", "jiuwen.message", Map.of("template", "b{{index}}"), Map.of())),
                loopConfigs,
                loopOutputs,
                List.of());
    }

    /**
     * IR with the legacy {@code configs.output_schema} form and no node-level declaration.
     *
     * @return IR map
     */
    private static Map<String, Object> legacyConfigsSchemaIr() {
        Map<String, Object> loopConfigs = new LinkedHashMap<>();
        loopConfigs.put("loopType", "number");
        loopConfigs.put("loopBody", List.of("body_1", "body_2"));
        loopConfigs.put("output_schema", Map.of("text", "result"));
        return loopIr(
                List.of(
                        irNode("body_1", "jiuwen.message", Map.of("template", "s{{index}}"), Map.of()),
                        irNode("body_2", "jiuwen.message", Map.of("template", "b{{index}}"), Map.of())),
                loopConfigs,
                Map.of(),
                List.of());
    }

    /**
     * IR whose loop body holds a {@code jiuwen.start} typed node in the middle.
     *
     * @return IR map
     */
    private static Map<String, Object> startTypedBodyIr() {
        Map<String, Object> loopConfigs = new LinkedHashMap<>();
        loopConfigs.put("loopType", "number");
        loopConfigs.put("loopBody", List.of("body_msg", "body_start", "body_msg2"));
        return loopIr(
                List.of(
                        irNode("body_msg", "jiuwen.message", Map.of("template", "a{{index}}"), Map.of()),
                        irNode("body_start", "jiuwen.start", Map.of(), Map.of()),
                        irNode("body_msg2", "jiuwen.message", Map.of("template", "b{{index}}"), Map.of())),
                loopConfigs,
                Map.of(),
                List.of());
    }

    /**
     * IR whose top-level connections carry the loop's virtual endpoints.
     *
     * @return IR map
     */
    private static Map<String, Object> virtualEndpointIr() {
        Map<String, Object> loopConfigs = new LinkedHashMap<>();
        loopConfigs.put("loopType", "number");
        loopConfigs.put("loopBody", List.of("body_a", "body_b"));
        return loopIr(
                List.of(
                        irNode("body_a", "jiuwen.message", Map.of("template", "a{{index}}"), Map.of()),
                        irNode("body_b", "jiuwen.message", Map.of("template", "b{{index}}"), Map.of())),
                loopConfigs,
                Map.of(),
                List.of(irEdge("node_loop_input", "body_b"), irEdge("body_a", "node_loop_output")));
    }

    /**
     * Assemble a loop IR: {@code node_start → node_loop → node_end} plus the body components.
     *
     * @param bodyNodes loop body components
     * @param loopConfigs loop node configs
     * @param loopOutputs loop node-level {@code outputs} declaration
     * @param extraConnections top-level connections beyond start→loop→end
     * @return IR map
     */
    private static Map<String, Object> loopIr(
            List<Map<String, Object>> bodyNodes,
            Map<String, Object> loopConfigs,
            Object loopOutputs,
            List<Map<String, Object>> extraConnections) {
        List<Map<String, Object>> components = new java.util.ArrayList<>();
        components.add(irNode("node_start", "jiuwen.start", Map.of(), Map.of()));
        components.add(irNode("node_loop", "jiuwen.loop", loopConfigs, loopOutputs));
        components.addAll(bodyNodes);
        components.add(irNode("node_end", "jiuwen.end",
                Map.of("responseTemplate", "{{result}}", "isStreamOut", false), Map.of()));

        List<Map<String, Object>> connections = new java.util.ArrayList<>();
        connections.add(irEdge("node_start", "node_loop"));
        connections.add(irEdge("node_loop", "node_end"));
        connections.addAll(extraConnections);

        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", LOOP_IR_WORKFLOW_ID);
        ir.put("components", components);
        ir.put("connections", connections);
        return ir;
    }

    /**
     * IR component entry.
     *
     * @param id component id
     * @param type IR type
     * @param configs configs
     * @param outputs node-level outputs declaration
     * @return component map
     */
    private static Map<String, Object> irNode(
            String id, String type, Map<String, Object> configs, Object outputs) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", id);
        node.put("type", type);
        node.put("name", id);
        node.put("configs", configs);
        node.put("inputs", Map.of());
        node.put("outputs", outputs);
        return node;
    }

    /**
     * IR connection entry.
     *
     * @param from source component id
     * @param to target component id
     * @return connection map
     */
    private static Map<String, Object> irEdge(String from, String to) {
        return Map.of(
                "source", Map.of("componentId", from),
                "target", Map.of("componentId", to));
    }

    /**
     * Assemble IR and return the loop component.
     *
     * @param ir IR map
     * @param loopId loop component id
     * @return assembled loop node
     */
    private static FlowLoopNode loopNodeFromIr(Map<String, Object> ir, String loopId) {
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir, IrAssembleContext.builder().workflowId(LOOP_IR_WORKFLOW_ID).build());
        return requireNode(workflow, loopId, FlowLoopNode.class);
    }

    /**
     * Assemble IR and return the loop's core group.
     *
     * @param ir IR map
     * @param loopId loop component id
     * @return core loop group
     */
    private static LoopGroup loopGroupOf(Map<String, Object> ir, String loopId) {
        Object group = loopNodeFromIr(ir, loopId).assembledLoop().component().getLoopGroup();
        if (!(group instanceof LoopGroup loopGroup)) {
            throw new AssertionError("expected LoopGroup");
        }
        return loopGroup;
    }

    /**
     * Read an assembled component out of the workflow graph.
     *
     * @param workflow assembled workflow
     * @param id component id
     * @param type expected component type
     * @param <T> component type
     * @return component
     */
    @SuppressWarnings("unchecked")
    private static <T> T requireNode(Workflow workflow, String id, Class<T> type) {
        if (!(workflow.getInternalDrawable() instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow internal drawable");
        }
        Executable<?, ?> exec = internal.getGraph().getNodes().get(id);
        assertThat(exec).as("assembled component %s", id).isInstanceOf(type);
        return (T) exec;
    }

    /**
     * 0.1.17 LoopGroup 收窄：startNodes/endNodes 不再提供公开 getter（仅 setter + 内部
     * validateConfiguredNodes 消费），M28 起止推导断言经反射读取字段以保持回归语义。
     *
     * @param group core loop group
     * @return configured start node ids
     */
    private static List<String> startNodesOf(LoopGroup group) {
        return readNodesField(group, "startNodes");
    }

    private static List<String> endNodesOf(LoopGroup group) {
        return readNodesField(group, "endNodes");
    }

    @SuppressWarnings("unchecked")
    private static List<String> readNodesField(LoopGroup group, String name) {
        try {
            java.lang.reflect.Field field = LoopGroup.class.getDeclaredField(name);
            field.setAccessible(true);
            return (List<String>) field.get(group);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}
