/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.exec.BranchRouteWiring;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowBranchNode;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;
import com.openjiuwen.studio.dsl.util.ConditionEvaluator;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * FEAT-031 ParamExtraction expanded-graph memory write-back: JSON LLM fields must land in
 * {@code MEMORY_VARIABLE.*} / {@code node_start.memory.*} so Branch / End refs observe the canary
 * (RT-031-04-27 / E3pe closing criterion).
 *
 * @since 0.1.2
 */
class ParamExtractionMemoryWriteBackTest {
    private static final String CANARY = "pe-canary-031";
    private static final String JSON_BODY =
            "{\"intermediate_param1\":\"" + CANARY + "\",\"accountName\":\"" + CANARY + "\"}";

    private final AtomicInteger modelCalls = new AtomicInteger();

    @BeforeEach
    void setUp() {
        modelCalls.set(0);
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                modelCalls.incrementAndGet();
                return new AssistantMessage(JSON_BODY);
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                return List.<AssistantMessageChunk>of().iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void irStudioMemoryRefs_rewritesStartMemoryToMemoryVariable() {
        assertThat(IrStudioMemoryRefs.convertString("${node_start.memory.intermediate_param1}"))
                .isEqualTo("${MEMORY_VARIABLE.intermediate_param1}");
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put(
                "components",
                List.of(Map.of(
                        "id",
                        "node_end",
                        "inputs",
                        Map.of("userFields", Map.of("result", "${node_start.memory.x}")))));
        IrStudioMemoryRefs.convertInPlace(ir);
        @SuppressWarnings("unchecked")
        Map<String, Object> end = (Map<String, Object>) ((List<?>) ir.get("components")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) ((Map<?, ?>) end.get("inputs")).get("userFields");
        assertThat(uf.get("result")).isEqualTo("${MEMORY_VARIABLE.x}");
    }

    @Test
    void memoryAwareInputs_wrapsOnlyWhenMemoryVariablePresent() {
        Map<String, Object> plain = Map.of("q", "${node_start.query}");
        assertThat(IrMemoryAwareInputs.wrapIfNeeded(plain)).isSameAs(plain);

        Map<String, Object> mem = Map.of("userFields", Map.of("result", "${MEMORY_VARIABLE.x}"));
        Object wrapped = IrMemoryAwareInputs.wrapIfNeeded(mem);
        assertThat(wrapped).isInstanceOf(Function.class);

        Map<String, Object> dump = Map.of(
                "io_state", Map.of(),
                "global_state", Map.of("MEMORY_VARIABLE", Map.of("x", CANARY)));
        @SuppressWarnings("unchecked")
        Function<Object, Object> fn = (Function<Object, Object>) wrapped;
        Object resolved = fn.apply(dump);
        assertThat(resolved).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) ((Map<?, ?>) resolved).get("userFields");
        assertThat(uf.get("result")).isEqualTo(CANARY);
    }

    @Test
    void conditionEvaluator_readsNestedMemoryPaths() {
        Map<String, Object> enriched = new LinkedHashMap<>();
        enriched.put("MEMORY_VARIABLE", Map.of("intermediate_param1", CANARY));
        enriched.put("node_start", Map.of("memory", Map.of("intermediate_param1", CANARY)));
        assertThat(ConditionEvaluator.matches(
                        "is_not_empty(${node_start.memory.intermediate_param1})", enriched))
                .isTrue();
        assertThat(ConditionEvaluator.matches(
                        "is_not_empty(${MEMORY_VARIABLE.intermediate_param1})", enriched))
                .isTrue();
    }

    @Test
    void expandedGraph_jsonLlmWriteBack_reachesEndViaStartMemoryRef() {
        FlowLlmNode llm = StudioEngineTestSupport.createFlowLlmNode("llm", jsonLlmConf());
        FlowEndNode end = endNode("node_end");

        Workflow flow = new Workflow(new WorkflowCard("wf-pe-mem", "pe"));
        flow.setStartComp("node_start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "llm", llm, Map.of("userFields", Map.of("query", "${node_start.query}")), null);
        flow.setEndComp(
                "node_end",
                end,
                Map.of("userFields", Map.of("result", "${node_start.memory.intermediate_param1}")),
                null);
        flow.addConnection("node_start", "llm");
        flow.addConnection("llm", "node_end");

        WorkflowOutput out = invoke(flow, "wf-pe-mem");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(modelCalls.get()).isEqualTo(1);
        assertThat(endResult(out)).isEqualTo(CANARY);
    }

    @Test
    void expandedGraph_memoryVariableRef_viaAwareInputs_reachesEnd() {
        FlowLlmNode llm = StudioEngineTestSupport.createFlowLlmNode("llm", jsonLlmConf());
        FlowEndNode end = endNode("node_end");
        Object endInputs =
                IrMemoryAwareInputs.wrapIfNeeded(
                        Map.of(
                                "userFields",
                                Map.of("result", "${MEMORY_VARIABLE.intermediate_param1}")));

        Workflow flow = new Workflow(new WorkflowCard("wf-pe-mv", "pe"));
        flow.setStartComp("node_start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "llm", llm, Map.of("userFields", Map.of("query", "${node_start.query}")), null);
        flow.setEndComp("node_end", end, endInputs, null);
        flow.addConnection("node_start", "llm");
        flow.addConnection("llm", "node_end");

        WorkflowOutput out = invoke(flow, "wf-pe-mv");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(endResult(out)).isEqualTo(CANARY);
    }

    @Test
    void expandedGraph_branchSeesWriteBack_endGetsCanary() {
        FlowLlmNode llm = StudioEngineTestSupport.createFlowLlmNode("llm", jsonLlmConf());
        Map<String, Object> branchConfigs =
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "branchId",
                                        "got",
                                        "boolExpression",
                                        "is_not_empty(${node_start.memory.intermediate_param1})"),
                                Map.of("branchId", "default", "isDefault", true)));
        FlowBranchNode branch = FlowBranchNode.fromConfigs("branch", branchConfigs);
        BranchRouteWiring.registerRoutes(
                branch,
                "branch",
                List.of(
                        Map.of(
                                "source",
                                Map.of("componentId", "branch", "branchId", "got"),
                                "target",
                                Map.of("componentId", "node_end")),
                        Map.of(
                                "source",
                                Map.of("componentId", "branch", "branchId", "default"),
                                "target",
                                Map.of("componentId", "node_end"))),
                branchConfigs);
        FlowEndNode end = endNode("node_end");

        Workflow flow = new Workflow(new WorkflowCard("wf-pe-br", "pe"));
        flow.setStartComp("node_start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "llm", llm, Map.of("userFields", Map.of("query", "${node_start.query}")), null);
        flow.addWorkflowComp("branch", branch, Map.of(), null);
        flow.setEndComp(
                "node_end",
                end,
                Map.of("userFields", Map.of("result", "${node_start.memory.intermediate_param1}")),
                null);
        flow.addConnection("node_start", "llm");
        flow.addConnection("llm", "branch");

        WorkflowOutput out = invoke(flow, "wf-pe-br");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(modelCalls.get()).isEqualTo(1);
        assertThat(endResult(out)).isEqualTo(CANARY);
    }

    @Test
    void studioIrSdk_assembleRewritesNodeStartMemoryRefs() {
        Map<String, Object> ir = paramExtractionLikeIr();
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("wf-pe-ir")
                                .modelMapping(mapping)
                                .build());
        assertThat(workflow).isNotNull();
        assertThat(IrModelMapping.collectModelNames(ir)).isEqualTo(Set.of("gpt-test"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> comps = (List<Map<String, Object>>) ir.get("components");
        Map<String, Object> endComp =
                comps.stream().filter(c -> "node_end".equals(c.get("id"))).findFirst().orElseThrow();
        @SuppressWarnings("unchecked")
        Map<String, Object> endInputs = (Map<String, Object>) endComp.get("inputs");
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) endInputs.get("userFields");
        assertThat(uf.get("result")).isEqualTo("${MEMORY_VARIABLE.intermediate_param1}");
    }

    private static WorkflowOutput invoke(Workflow flow, String sessionId) {
        WorkflowSession session =
                new WorkflowSession(sessionId, null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "extract me"), session, null);
    }

    private static FlowEndNode endNode(String id) {
        return FlowEndNode.fromConfigs(
                id,
                Map.of(
                        "responseTemplate",
                        "{{result}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(Map.of("id", "result", "type", "string")),
                                "outputs",
                                List.of())));
    }

    private static Map<String, Object> jsonLlmConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://localhost")));
        conf.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        conf.put("deployMode", "cloud");
        conf.put("responseFormat", Map.of("type", "json"));
        conf.put("enableHistory", false);
        conf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(Map.of("id", "query", "type", "string")),
                        "outputs",
                        List.of(
                                Map.of("id", "intermediate_param1", "type", "string"),
                                Map.of("id", "accountName", "type", "string"))));
        return conf;
    }

    private static Map<String, Object> paramExtractionLikeIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-pe-ir");
        ir.put("components", List.of(peStartComponent(), peLlmComponent(), peEndComponent()));
        ir.put("connections", peConnections());
        return ir;
    }

    private static Map<String, Object> peStartComponent() {
        return Map.of(
                "id",
                "node_start",
                "type",
                "jiuwen.start",
                "configs",
                Map.of("userFields", Map.of("query", "")),
                "inputs",
                Map.of("userFields", Map.of("query", "")));
    }

    private static Map<String, Object> peLlmComponent() {
        return Map.of(
                "id",
                "node_llm",
                "type",
                "jiuwen.LLMComponent",
                "configs",
                peLlmConfigs(),
                "inputs",
                Map.of("userFields", Map.of("query", "${node_start.userFields.query}")));
    }

    private static Map<String, Object> peLlmConfigs() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("model", Map.of("modelName", "gpt-test", "modelType", "OpenAI"));
        configs.put("deployMode", "cloud");
        configs.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        configs.put("responseFormat", Map.of("type", "json"));
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "intermediate_param1", "type", "string"))));
        return configs;
    }

    private static Map<String, Object> peEndComponent() {
        return Map.of(
                "id",
                "node_end",
                "type",
                "jiuwen.end",
                "configs",
                peEndConfigs(),
                "inputs",
                Map.of(
                        "userFields",
                        Map.of("result", "${node_start.memory.intermediate_param1}")));
    }

    private static Map<String, Object> peEndConfigs() {
        return Map.of(
                "responseMode",
                "directResponse",
                "responseTemplate",
                "{{result}}",
                "userFields",
                Map.of(
                        "inputs",
                        List.of(Map.of("id", "result", "type", "string")),
                        "outputs",
                        List.of()));
    }

    private static List<Map<String, Object>> peConnections() {
        return List.of(
                Map.of(
                        "source",
                        Map.of("componentId", "node_start"),
                        "target",
                        Map.of("componentId", "node_llm")),
                Map.of(
                        "source",
                        Map.of("componentId", "node_llm"),
                        "target",
                        Map.of("componentId", "node_end")));
    }

    private static String endResult(WorkflowOutput out) {
        Object result = out.getResult();
        if (!(result instanceof Map<?, ?> m)) {
            return "";
        }
        Object answer = m.get("result");
        if (answer == null) {
            Object uf = m.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                answer = um.get("result");
            }
        }
        if (answer == null) {
            answer = m.get("responseContent");
        }
        return answer == null ? "" : String.valueOf(answer);
    }
}
