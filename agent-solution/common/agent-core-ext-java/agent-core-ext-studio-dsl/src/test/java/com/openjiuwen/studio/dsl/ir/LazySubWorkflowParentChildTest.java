/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.stream.OutputSchema;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.flowstart.FlowStartConfig;
import com.openjiuwen.studio.dsl.flowstart.FlowStartEngine;
import com.openjiuwen.studio.dsl.store.InMemoryConversationValsStore;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-031 ISSUE J: Lazy subgraph identity and parent-facing {@code responseContent}.
 *
 * @since 0.1.2
 */
class LazySubWorkflowParentChildTest {
    private static final String CANARY = "rt-031-04-27-e3s-child-echo";

    @Test
    void wrapFillsResponseContentFromAnswerAlias() {
        @SuppressWarnings("unchecked")
        final Map<String, Object> wrapped =
                (Map<String, Object>)
                        LazySubWorkflowComponent.wrapParentFacingResult(
                                Map.of("answer", CANARY));
        assertThat(wrapped)
                .containsEntry("responseContent", CANARY)
                .containsEntry("answer", CANARY)
                .containsEntry("result", CANARY);
    }

    @Test
    void wrapKeepsExistingResponseContent() {
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("responseContent", CANARY);
        raw.put("answer", "other");
        @SuppressWarnings("unchecked")
        final Map<String, Object> wrapped =
                (Map<String, Object>)
                        LazySubWorkflowComponent.wrapParentFacingResult(raw);
        assertThat(wrapped)
                .containsEntry("responseContent", CANARY)
                .containsEntry("answer", "other");
    }

    @Test
    void wrapPromotesTopLevelUserFieldsLikePython() {
        final String predomain = "转账服务";
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("answer", "{\"predomain\":\"" + predomain + "\"}");
        raw.put(
                "userFields",
                Map.of("predomain", predomain, "judgementLLM", "1"));
        @SuppressWarnings("unchecked")
        final Map<String, Object> wrapped =
                (Map<String, Object>)
                        LazySubWorkflowComponent.wrapParentFacingResult(raw);
        assertThat(wrapped.get("userFields")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        final Map<String, Object> uf =
                (Map<String, Object>) wrapped.get("userFields");
        assertThat(uf)
                .containsEntry("predomain", predomain)
                .containsEntry("judgementLLM", "1")
                .containsKey("responseContent");
    }

    @Test
    void wrapPromotesStreamDataUserFieldsLikePython() {
        final String predomain = "转账服务";
        final Map<String, Object> endData = new LinkedHashMap<>();
        endData.put("answer", "{\"predomain\":\"" + predomain + "\"}");
        endData.put(
                "userFields",
                Map.of("predomain", predomain, "judgementLLM", "1"));
        final Map<String, Object> raw =
                Map.of(
                        "stream",
                        List.of(
                                Map.of(
                                        "type",
                                        "message_end",
                                        "index",
                                        1,
                                        "data",
                                        endData)));
        @SuppressWarnings("unchecked")
        final Map<String, Object> wrapped =
                (Map<String, Object>)
                        LazySubWorkflowComponent.wrapParentFacingResult(raw);
        @SuppressWarnings("unchecked")
        final Map<String, Object> uf =
                (Map<String, Object>) wrapped.get("userFields");
        assertThat(uf)
                .as("parent ${composite.userFields.predomain} from stream")
                .containsEntry("predomain", predomain)
                .containsEntry("judgementLLM", "1");
    }

    @Test
    void parentMapsPredomainFromChildEndUserFields() {
        final Workflow parent = assemblePredomainParent();
        final WorkflowOutput out =
                invokeWithQuery(parent, "j-parent-predomain", "unused");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult()))
                .as("composite userFields.predomain from child End")
                .contains("转账服务");
    }

    @Test
    void graphInvokerTrueWithoutMaterialize() {
        LazySubWorkflowComponent lazy = new LazySubWorkflowComponent(this::failIfBuilt);
        assertThat(lazy.graphInvoker()).isTrue();
        assertThat(lazy.componentType()).isEqualTo("SubWorkflowComponent");
        assertThat(lazy.isMaterialized()).isFalse();
    }

    @Test
    void childStandaloneContainsCanary() {
        Workflow child =
                StudioIrSdk.loadWorkflow(
                        childIr(), IrAssembleContext.builder().workflowId("j-child").build());
        WorkflowOutput out = invoke(child, "j-child-alone");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult())).contains(CANARY);
    }

    @Test
    void parentInvokeReturnsChildCanaryWithoutHang() {
        Workflow parent = assembleParent();
        long started = System.nanoTime();
        WorkflowOutput out = invoke(parent, "j-parent-child");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertThat(elapsedMs).as("must not wait for 60s drain").isLessThan(15_000L);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult()))
                .as("parent end must read subworkflow.responseContent")
                .contains(CANARY);
    }

    /**
     * SIT blocking wire (message/send → parent.invoke): child End often has
     * {@code isStreamOut=true}, so Core {@code invokeSubWorkflow} returns
     * {@code {stream:[…]}} only. Parent must still promote canary into
     * {@code responseContent} (stream wire already covered by wrap unit tests).
     */
    @Test
    void parentInvokePromotesCanaryWhenChildEndIsStreamOut() {
        Workflow parent =
                StudioIrSdk.loadWorkflow(
                        parentIr(),
                        IrAssembleContext.builder()
                                .workflowId("j-parent-blocking-stream-child")
                                .childIrLoader(path -> childIrStreamOut())
                                .build());
        long started = System.nanoTime();
        WorkflowOutput out = invoke(parent, "j-parent-blocking-stream-child");
        long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
        assertThat(elapsedMs).as("must not wait for 60s drain").isLessThan(15_000L);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(out.getResult())
                .as("blocking parent must not finish with WorkflowOutput.result=null")
                .isNotNull();
        assertThat(flatten(out.getResult()))
                .as("blocking wire: child stream frames must fill subworkflow.responseContent")
                .contains(CANARY);
    }

    /**
     * Same corpus as SIT: parent End {@code isStreamOut=true} (streaming-shaped IR) but
     * host calls {@code workflow.invoke} (A2A message/send). Must still surface canary —
     * not {@code WorkflowOutput{result=null}}.
     *
     * <p>Core 0.1.17 inlined the A2A normalization into {@code WorkflowAgent.invoke}
     * ({@code directInvokeMapView} / {@code normalizeCompletedStages}) and removed the
     * private {@code normalizeInvokeOutput} hook, so the parity check pins the normalized
     * shape {@code Workflow.invoke} itself produces on the blocking wire.
     */
    @Test
    void parentInvokeWithStreamOutEndSurfacesChildCanary() {
        Map<String, Object> ir = parentIrWithStreamOutEnd();
        Workflow parent =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("j-parent-streamout-blocking")
                                .childIrLoader(path -> childIrStreamOut())
                                .build());
        WorkflowOutput out = invoke(parent, "j-parent-streamout-blocking");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(out.getResult())
                .as("message/send on streamOut parent must not yield result=null")
                .isNotNull();
        assertThat(describeResult(out.getResult()))
                .as("canary must appear in WorkflowOutput under blocking wire")
                .contains(CANARY);

        assertThat(out.getResult())
                .as("normalized blocking-wire result is a completed chunk list")
                .isInstanceOf(List.class);
        assertThat(((List<?>) out.getResult()).stream()
                        .filter(OutputSchema.class::isInstance)
                        .map(OutputSchema.class::cast)
                        .anyMatch(schema -> "workflow_final".equals(schema.getType())))
                .as("normalized result must carry a workflow_final frame")
                .isTrue();
        assertThat(String.valueOf(out.getResult()))
                .as("normalized result must not package result=null")
                .doesNotContain("result=null")
                .contains(CANARY);
    }

    /**
     * Control: same streamOut parent via {@code workflow.stream} must surface canary.
     */
    @Test
    void parentStreamWithStreamOutEndSurfacesChildCanary() {
        Map<String, Object> ir = parentIrWithStreamOutEnd();
        Workflow parent =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("j-parent-streamout-stream")
                                .childIrLoader(path -> childIrStreamOut())
                                .build());
        WorkflowSession session =
                new WorkflowSession("j-parent-streamout-stream", null, null, InMemoryState.create(), null);
        StringBuilder buf = new StringBuilder();
        parent.stream(Map.of("query", "hello"), session, null)
                .forEachRemaining(chunk -> buf.append(describeResult(chunk)));
        assertThat(buf.toString()).as("stream wire control").contains(CANARY);
    }

    /**
     * Dump chunk payloads for assertions / failure messages.
     *
     * @param result invoke/stream result
     * @return text
     */
    private static String describeResult(Object result) {
        if (result == null) {
            return "null";
        }
        if (result instanceof List<?> list) {
            StringBuilder sb = new StringBuilder();
            for (Object item : list) {
                sb.append(describeResult(item)).append('|');
            }
            return sb.toString();
        }
        if (result instanceof OutputSchema schema) {
            return "OutputSchema{type="
                    + schema.getType()
                    + ",payload="
                    + describeResult(schema.getPayload())
                    + '}';
        }
        if (result instanceof Map<?, ?> m) {
            return String.valueOf(m);
        }
        return String.valueOf(result);
    }

    @Test
    void parentInvokePassesStartQueryIntoChildEcho() {
        Workflow parent = assembleEchoParent();
        WorkflowOutput out = invokeWithQuery(parent, "j-parent-echo", CANARY);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult()))
                .as("child must echo parent start query, not an empty message")
                .contains(CANARY);
    }

    @Test
    void parentInvokePassesLiteralCompositeSystemQuery() {
        Workflow parent =
                StudioIrSdk.loadWorkflow(
                        parentIrWith(literalQueryComposite()),
                        IrAssembleContext.builder()
                                .workflowId("j-parent-literal")
                                .childIrLoader(path -> echoChildIr())
                                .build());
        WorkflowOutput out = invokeWithQuery(parent, "j-parent-literal", "hello");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult()))
                .as("literal composite systemFields.query must reach child start")
                .contains(CANARY);
    }

    @Test
    void flattenChildStartInputsPromotesSystemFieldsQuery() {
        final Map<String, Object> flat =
                LazySubWorkflowComponent.flattenChildStartInputs(
                        Map.of("systemFields", Map.of("query", CANARY)));
        assertThat(flat).containsEntry("query", CANARY);
    }

    @Test
    void flattenChildStartInputsSpreadsUserFieldsLikePython() {
        final Map<String, Object> userFields =
                Map.of("last_user_input", CANARY, "menu_list", List.of("a"));
        final Map<String, Object> flat =
                LazySubWorkflowComponent.flattenChildStartInputs(
                        Map.of(
                                "systemFields",
                                Map.of("query", CANARY),
                                "userFields",
                                userFields));
        assertThat(flat)
                .containsEntry("query", CANARY)
                .containsEntry("last_user_input", CANARY)
                .containsEntry("menu_list", List.of("a"));
    }

    @Test
    void flattenChildStartInputsFoldsMemoryAndUserFieldsIntoGlobals() {
        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("systemFields", Map.of("query", CANARY));
        raw.put("userFields", Map.of("ori_cardList", List.of(Map.of("cardAlias", "储蓄卡"))));
        raw.put("memory", Map.of("payer", Map.of("payCard", "n储蓄卡")));

        final Map<String, Object> flat =
                LazySubWorkflowComponent.flattenChildStartInputs(raw);

        assertThat(flat).containsEntry("query", CANARY);
        assertThat(flat.get("global_variables")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        final Map<String, Object> globals =
                (Map<String, Object>) flat.get("global_variables");
        assertThat(globals)
                .containsEntry("payer", Map.of("payCard", "n储蓄卡"))
                .containsEntry("ori_cardList", List.of(Map.of("cardAlias", "储蓄卡")))
                .containsEntry("userId", "");
        assertThat(flat)
                .containsEntry("_REQUEST", globals)
                .containsEntry("_request", globals);
    }

    @Test
    void childStartPrefersParentMemoryOverPredefinedSessionDefault() {
        final List<Map<String, Object>> memSchema =
                List.of(
                        Map.of(
                                "id", "payer",
                                "type", "object",
                                "storage_method", "assignment",
                                "aging_level", "session",
                                "default_value", "{\"payCard\":\"换个付款卡\"}",
                                "schema",
                                        List.of(
                                                Map.of(
                                                        "id", "payCard",
                                                        "type", "string",
                                                        "storage_method", "assignment",
                                                        "aging_level", "session",
                                                        "default_value", ""))));
        final Map<String, Object> configs =
                Map.of(
                        "preDefinedFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id", "memory",
                                                "type", "object",
                                                "required", true,
                                                "sourceType", "null",
                                                "schema", memSchema))));
        final FlowStartEngine engine =
                new FlowStartEngine(
                        "node_start",
                        FlowStartConfig.fromNodeConfigs(configs, "node_start"),
                        null,
                        new InMemoryConversationValsStore());

        final Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("systemFields", Map.of("query", CANARY));
        raw.put("userFields", Map.of("ori_cardList", List.of(Map.of("cardAlias", "储蓄卡"))));
        raw.put("memory", Map.of("payer", Map.of("payCard", "n储蓄卡")));
        final Map<String, Object> flat =
                LazySubWorkflowComponent.flattenChildStartInputs(raw);

        final Map<String, Object> out = engine.invoke(flat, null);
        @SuppressWarnings("unchecked")
        final Map<String, Object> memory = (Map<String, Object>) out.get("memory");
        assertThat(memory.get("payer")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        final Map<String, Object> payer = (Map<String, Object>) memory.get("payer");
        assertThat(payer)
                .as("parent memory.payer must beat the Start preDefinedFields default")
                .containsEntry("payCard", "n储蓄卡");
    }

    @Test
    void parentMapsLastUserInputFromSystemFieldsQuery() {
        final Workflow parent = assembleLastUserInputParent();
        final WorkflowOutput out =
                invokeWithQuery(parent, "j-parent-lui", CANARY);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(flatten(out.getResult()))
                .as("last_user_input from parent systemFields.query")
                .contains(CANARY);
    }

    @Test
    void toChildInvokeArgFlattensEnvelopeInputs() {
        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                (Map<String, Object>)
                        LazySubWorkflowComponent.toChildInvokeArg(
                                Map.of(
                                        "inputs",
                                        Map.of("systemFields", Map.of("query", CANARY)),
                                        "config",
                                        Map.of()));
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = (Map<String, Object>) out.get("inputs");
        assertThat(inputs).containsEntry("query", CANARY);
    }

    @Test
    void wrapFillsFromNestedUserFields() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("userFields", Map.of("result", CANARY));
        @SuppressWarnings("unchecked")
        Map<String, Object> wrapped =
                (Map<String, Object>) LazySubWorkflowComponent.wrapParentFacingResult(raw);
        assertThat(wrapped).containsEntry("responseContent", CANARY);
    }

    @Test
    void wrapFillsFromStreamLastChunk() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("stream", List.of(Map.of("type", "delta"), Map.of("answer", CANARY)));
        @SuppressWarnings("unchecked")
        Map<String, Object> wrapped =
                (Map<String, Object>) LazySubWorkflowComponent.wrapParentFacingResult(raw);
        assertThat(wrapped).containsEntry("responseContent", CANARY);
        assertThat(wrapped.get("userFields")).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) wrapped.get("userFields");
        assertThat(userFields).containsEntry("responseContent", CANARY);
    }

    @Test
    void wrapFillsFromSitShapedStreamDataAnswer() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put(
                "stream",
                List.of(
                        Map.of("index", 0, "data", Map.of("answer", CANARY, "type", "partial")),
                        Map.of("index", 1, "data", Map.of("answer", CANARY))));
        @SuppressWarnings("unchecked")
        Map<String, Object> wrapped =
                (Map<String, Object>) LazySubWorkflowComponent.wrapParentFacingResult(raw);
        assertThat(wrapped)
                .as("streaming parent gets {stream:[…]} only; must promote data.answer")
                .containsEntry("responseContent", CANARY)
                .containsEntry("answer", CANARY)
                .containsEntry("result", CANARY);
        @SuppressWarnings("unchecked")
        Map<String, Object> userFields = (Map<String, Object>) wrapped.get("userFields");
        assertThat(userFields)
                .as("Studio branch refs ${node.userFields.responseContent}")
                .containsEntry("responseContent", CANARY);
    }

    @Test
    void contentFromChunkReadsNestedDataAnswer() {
        assertThat(
                        LazySubWorkflowComponent.contentFromChunk(
                                Map.of("index", 0, "data", Map.of("answer", CANARY))))
                .isEqualTo(CANARY);
    }

    /**
     * Builder that must not run during identity checks.
     *
     * @return never
     */
    private Workflow failIfBuilt() {
        throw new AssertionError("identity must not materialize");
    }

    /**
     * Assemble parent start → composite → end with a message child.
     *
     * @return parent workflow
     */
    private static Workflow assembleParent() {
        return StudioIrSdk.loadWorkflow(
                parentIr(),
                IrAssembleContext.builder()
                        .workflowId("j-parent")
                        .childIrLoader(path -> childIr())
                        .build());
    }

    /**
     * Parent whose child message echoes start {@code query}.
     *
     * @return parent workflow
     */
    private static Workflow assembleEchoParent() {
        return StudioIrSdk.loadWorkflow(
                parentIrWith(studioCompositeNode()),
                IrAssembleContext.builder()
                        .workflowId("j-parent-echo")
                        .childIrLoader(path -> echoChildIr())
                        .build());
    }

    /**
     * Parent mapping {@code last_user_input} from
     * {@code node_start.systemFields.query} into the child.
     *
     * @return parent workflow
     */
    private static Workflow assembleLastUserInputParent() {
        return StudioIrSdk.loadWorkflow(
                parentIrWith(lastUserInputCompositeNode()),
                IrAssembleContext.builder()
                        .workflowId("j-parent-lui")
                        .childIrLoader(path -> lastUserInputChildIr())
                        .build());
    }

    /**
     * Parent End reads {@code node_subworkflow.userFields.predomain}
     * (RAG-result-processing binding shape).
     *
     * @return parent workflow
     */
    private static Workflow assemblePredomainParent() {
        final Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-parent-predomain");
        final String predomainRef =
                "${node_subworkflow.userFields.predomain}";
        ir.put(
                "components",
                List.of(
                        queryStart(),
                        predomainCompositeNode(),
                        endNode(predomainRef)));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_subworkflow"),
                        edge("node_subworkflow", "node_end")));
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("j-parent-predomain")
                        .childIrLoader(path -> predomainChildIr())
                        .build());
    }

    /**
     * Parent IR reading {@code node_subworkflow.responseContent}.
     *
     * @return IR map
     */
    private static Map<String, Object> parentIr() {
        return parentIrWith(compositeNode());
    }

    /**
     * Parent with streamOut End (Studio export shape) reading subworkflow responseContent.
     *
     * @return IR map
     */
    private static Map<String, Object> parentIrWithStreamOutEnd() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-parent");
        ir.put(
                "components",
                List.of(
                        queryStart(),
                        compositeNode(),
                        endNode("${node_subworkflow.responseContent}", true)));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_subworkflow"), edge("node_subworkflow", "node_end")));
        return ir;
    }

    /**
     * Parent graph with a given composite node.
     *
     * @param composite nested workflow node
     * @return IR map
     */
    private static Map<String, Object> parentIrWith(Map<String, Object> composite) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-parent");
        ir.put("components", List.of(queryStart(), composite, parentEnd()));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_subworkflow"), edge("node_subworkflow", "node_end")));
        return ir;
    }

    /**
     * Child start → message → end echoing the canary.
     *
     * @return IR map
     */
    private static Map<String, Object> childIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-child");
        ir.put("components", List.of(queryStart(), messageNode(), childEnd()));
        ir.put("connections", List.of(edge("node_start", "node_echo"), edge("node_echo", "node_end")));
        return ir;
    }

    /**
     * Same as {@link #childIr()} but End {@code isStreamOut=true} (Studio default).
     *
     * @return IR map
     */
    private static Map<String, Object> childIrStreamOut() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-child-stream");
        ir.put("components", List.of(queryStart(), messageNode(), endNode("${node_echo.result}", true)));
        ir.put("connections", List.of(edge("node_start", "node_echo"), edge("node_echo", "node_end")));
        return ir;
    }

    /**
     * Child start → message → end echoing {@code {{query}}}.
     *
     * @return IR map
     */
    private static Map<String, Object> echoChildIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-child-echo");
        ir.put("components", List.of(queryStart(), echoMessageNode(), childEnd()));
        ir.put("connections", List.of(edge("node_start", "node_echo"), edge("node_echo", "node_end")));
        return ir;
    }

    /**
     * Start node with query system field.
     *
     * @return component
     */
    private static Map<String, Object> queryStart() {
        Map<String, Object> query = Map.of("sourceType", "input", "id", "query", "type", "string");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put(
                "configs",
                Map.of(
                        "systemFields",
                        Map.of("inputs", List.of(query), "outputs", List.of(query)),
                        "userFields",
                        Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of()));
        n.put("outputs", Map.of("systemFields", Map.of("query", ""), "userFields", Map.of()));
        return n;
    }

    /**
     * Nested workflow node.
     *
     * @return component
     */
    private static Map<String, Object> compositeNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_subworkflow");
        n.put("type", "jiuwen.workflowComposite");
        n.put("configs", Map.of("reference", Map.of("path", "ir/child.json", "id", "j-child")));
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    /**
     * Studio composite: nested {@code inputs.systemFields.query} ref to parent start.
     *
     * @return component
     */
    private static Map<String, Object> studioCompositeNode() {
        Map<String, Object> n = compositeNode();
        n.put(
                "inputs",
                Map.of(
                        "systemFields",
                        Map.of("query", "${node_start.systemFields.query}"),
                        "userFields",
                        Map.of()));
        n.put("outputs", Map.of("responseContent", "", "userFields", Map.of(), "systemFields", Map.of()));
        return n;
    }

    /**
     * Composite mapping {@code systemFields.query} and
     * {@code userFields.last_user_input}.
     *
     * @return component
     */
    private static Map<String, Object> lastUserInputCompositeNode() {
        final String queryRef = "${node_start.systemFields.query}";
        final Map<String, Object> n = compositeNode();
        n.put(
                "inputs",
                Map.of(
                        "systemFields",
                        Map.of("query", queryRef),
                        "userFields",
                        Map.of("last_user_input", queryRef)));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    /**
     * Child whose End reads start {@code userFields.last_user_input}.
     *
     * @return IR map
     */
    private static Map<String, Object> lastUserInputChildIr() {
        final Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-child-lui");
        final String luiRef = "${node_start.userFields.last_user_input}";
        ir.put(
                "components",
                List.of(lastUserInputStart(), endNode(luiRef)));
        ir.put("connections", List.of(edge("node_start", "node_end")));
        return ir;
    }

    /**
     * Composite whose child End exposes {@code userFields.predomain}.
     *
     * @return component
     */
    private static Map<String, Object> predomainCompositeNode() {
        final Map<String, Object> n = compositeNode();
        n.put("inputs", Map.of("userFields", Map.of()));
        n.put("outputs", Map.of("responseContent", "", "userFields", Map.of()));
        return n;
    }

    /**
     * Child End carries literal {@code predomain} in userFields.
     *
     * @return IR map
     */
    private static Map<String, Object> predomainChildIr() {
        final Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "j-child-predomain");
        ir.put(
                "components",
                List.of(queryStart(), predomainEnd()));
        ir.put("connections", List.of(edge("node_start", "node_end")));
        return ir;
    }

    /**
     * Child End with literal {@code predomain}; {@code isStreamOut=true} so
     * Core returns {@code {stream=[…]}} (the path that dropped userFields).
     *
     * @return component
     */
    private static Map<String, Object> predomainEnd() {
        final String predomain = "转账服务";
        final Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseTemplate",
                        "{\"predomain\":{{predomain}}}",
                        "isStreamOut",
                        true,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "sourceType",
                                                "input",
                                                "id",
                                                "predomain",
                                                "type",
                                                "string")),
                                "outputs",
                                List.of())));
        n.put(
                "inputs",
                Map.of("userFields", Map.of("predomain", predomain)));
        n.put("outputs", Map.of());
        return n;
    }

    /**
     * Child start declaring {@code last_user_input} (Studio shape).
     *
     * @return component
     */
    private static Map<String, Object> lastUserInputStart() {
        final Map<String, Object> query =
                Map.of("sourceType", "input", "id", "query", "type", "string");
        final Map<String, Object> lui =
                Map.of(
                        "sourceType",
                        "input",
                        "id",
                        "last_user_input",
                        "type",
                        "string");
        final Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put(
                "configs",
                Map.of(
                        "systemFields",
                        Map.of(
                                "inputs",
                                List.of(query),
                                "outputs",
                                List.of(query)),
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(lui),
                                "outputs",
                                List.of(lui))));
        n.put(
                "inputs",
                Map.of(
                        "systemFields",
                        Map.of("query", ""),
                        "userFields",
                        Map.of("last_user_input", "")));
        n.put(
                "outputs",
                Map.of(
                        "systemFields",
                        Map.of("query", ""),
                        "userFields",
                        Map.of("last_user_input", "")));
        return n;
    }

    /**
     * Composite with a literal canary in {@code inputs.systemFields.query}.
     *
     * @return component
     */
    private static Map<String, Object> literalQueryComposite() {
        Map<String, Object> n = compositeNode();
        n.put("inputs", Map.of("systemFields", Map.of("query", CANARY), "userFields", Map.of()));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    /**
     * Child message with a template (fixed canary or {@code {{query}}} echo).
     *
     * @return component
     */
    private static Map<String, Object> messageNode() {
        return messageNodeWithTemplate(CANARY);
    }

    /**
     * Child message echoing {@code {{query}}} from child start.
     *
     * @return component
     */
    private static Map<String, Object> echoMessageNode() {
        return messageNodeWithTemplate("{{query}}");
    }

    /**
     * Child message with the given template.
     *
     * @param template message template
     * @return component
     */
    private static Map<String, Object> messageNodeWithTemplate(String template) {
        Map<String, Object> queryRef =
                Map.of(
                        "sourceType",
                        "ref",
                        "id",
                        "query",
                        "type",
                        "string",
                        "value",
                        "${node_start.systemFields.query}");
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_echo");
        n.put("type", "jiuwen.message");
        n.put(
                "configs",
                Map.of(
                        "template",
                        template,
                        "userFields",
                        Map.of("inputs", List.of(queryRef), "outputs", List.of()),
                        "systemFields",
                        Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of());
        return n;
    }

    /**
     * Child end reading message result.
     *
     * @return component
     */
    private static Map<String, Object> childEnd() {
        return endNode("${node_echo.result}");
    }

    /**
     * Parent end reading composite {@code responseContent}.
     *
     * @return component
     */
    private static Map<String, Object> parentEnd() {
        return endNode("${node_subworkflow.responseContent}");
    }

    /**
     * End node with a result ref ({@code isStreamOut=false}).
     *
     * @param ref template ref
     * @return component
     */
    private static Map<String, Object> endNode(String ref) {
        return endNode(ref, false);
    }

    /**
     * End node with a result ref.
     *
     * @param ref template ref
     * @param streamOut end isStreamOut
     * @return component
     */
    private static Map<String, Object> endNode(String ref, boolean streamOut) {
        Map<String, Object> field =
                Map.of("sourceType", "ref", "id", "result", "type", "string", "value", ref);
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
                        "isStreamOut",
                        streamOut,
                        "userFields",
                        Map.of("inputs", List.of(field), "outputs", List.of()),
                        "systemFields",
                        Map.of("inputs", List.of(), "outputs", List.of())));
        n.put("inputs", Map.of("userFields", Map.of("result", ref)));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    /**
     * Linear edge.
     *
     * @param from source
     * @param to target
     * @return connection
     */
    private static Map<String, Object> edge(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    /**
     * Invoke with a fresh in-memory session.
     *
     * @param workflow assembled workflow
     * @param sessionNs session namespace
     * @return invoke output
     */
    private static WorkflowOutput invoke(Workflow workflow, String sessionNs) {
        return invokeWithQuery(workflow, sessionNs, "hello");
    }

    /**
     * Invoke with a caller-supplied start query.
     *
     * @param workflow assembled workflow
     * @param sessionNs session namespace
     * @param query start query
     * @return invoke output
     */
    private static WorkflowOutput invokeWithQuery(Workflow workflow, String sessionNs, String query) {
        WorkflowSession session =
                new WorkflowSession(sessionNs, null, null, InMemoryState.create(), null);
        return workflow.invoke(Map.of("query", query), session, null);
    }

    /**
     * Flatten workflow result; prefer responseContent/answer/result over query leakage.
     *
     * @param result invoke result
     * @return text
     */
    private static String flatten(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof Map<?, ?> m) {
            return flattenMap(m);
        }
        return String.valueOf(result);
    }

    /**
     * Read canary from alias keys or nested userFields.
     *
     * @param m result map
     * @return text
     */
    private static String flattenMap(Map<?, ?> m) {
        String fromAliases = aliasCanary(m);
        if (!fromAliases.isEmpty()) {
            return fromAliases;
        }
        String fromUserFields = userFieldCanary(m);
        if (!fromUserFields.isEmpty()) {
            return fromUserFields;
        }
        return "";
    }

    /**
     * First non-blank alias that is not a dumped nested map.
     *
     * @param m result map
     * @return text or empty
     */
    private static String aliasCanary(Map<?, ?> m) {
        for (String key : List.of("responseContent", "answer", "result")) {
            String hit = aliasValueCanary(m.get(key));
            if (!hit.isEmpty()) {
                return hit;
            }
        }
        return "";
    }

    /**
     * Scalar alias or recursive nested-map flatten that contains the canary.
     *
     * @param v alias value
     * @return text or empty
     */
    private static String aliasValueCanary(Object v) {
        if (v instanceof CharSequence cs && !cs.toString().isBlank() && !isNestedMapText(cs)) {
            return cs.toString();
        }
        if (!(v instanceof Map<?, ?> nested)) {
            return "";
        }
        String inner = flatten(nested);
        return inner.contains(CANARY) ? inner : "";
    }

    /**
     * Canary from {@code userFields.result}.
     *
     * @param m result map
     * @return text or empty
     */
    private static String userFieldCanary(Map<?, ?> m) {
        Object uf = m.get("userFields");
        if (!(uf instanceof Map<?, ?> nested)) {
            return "";
        }
        Object nestedResult = nested.get("result");
        if (nestedResult != null && String.valueOf(nestedResult).contains(CANARY)) {
            return String.valueOf(nestedResult);
        }
        return "";
    }

    /**
     * True when a string looks like a dumped map, not a scalar canary.
     *
     * @param cs text
     * @return whether it is a map dump
     */
    private static boolean isNestedMapText(CharSequence cs) {
        String s = cs.toString().trim();
        return s.startsWith("{") && s.contains("node_id=");
    }
}
