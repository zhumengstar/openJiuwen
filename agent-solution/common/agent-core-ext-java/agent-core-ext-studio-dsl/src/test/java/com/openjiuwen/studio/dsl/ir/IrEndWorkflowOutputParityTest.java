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
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Regression for empty {@link WorkflowOutput#getResult()}: Python {@code set_end_comp} omits
 * {@code outputs_schema}; Java must pass {@code null} (not {@code Map.of()}) so
 * {@code Vertex.postInvoke} does not {@code getBySchema} the end payload down to {@code {}}.
 *
 * @since 0.1.1
 */
class IrEndWorkflowOutputParityTest {
    private static final String LLM_TEXT = "三字：你好呀";

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(LLM_TEXT);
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
    void irAssembler_endOutputsSchemaIsNull_evenWhenIrDeclaresOutputs() throws Exception {
        Map<String, Object> ir = minimalLlmIr(true);
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("wf-end-out")
                                .modelMapping(mapping)
                                .build());

        assertThat(endOutputsSchema(workflow, "node_end"))
                .as("Python set_end_comp never passes outputs_schema")
                .isNull();
    }

    @Test
    void emptyOutputsSchema_wipesWorkflowOutput_nullPreservesAnswer() {
        // Contrasts the bug (Map.of outputsSchema) vs the Python-aligned fix (null).
        assertThat(invokeWithEndOutputsSchema(Map.of()).getResult()).isEqualTo(Map.of());
        WorkflowOutput ok = invokeWithEndOutputsSchema(null);
        assertThat(ok.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(endAnswer(ok)).isEqualTo(LLM_TEXT);
    }

    private static WorkflowOutput invokeWithEndOutputsSchema(Object endOutputsSchema) {
        Map<String, Object> llmConf = new LinkedHashMap<>();
        llmConf.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://localhost")));
        llmConf.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        llmConf.put("deployMode", "cloud");
        llmConf.put("responseFormat", Map.of("type", "text"));
        llmConf.put("enableHistory", false);
        llmConf.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(Map.of("id", "query", "type", "string")),
                        "outputs",
                        List.of(Map.of("id", "answer", "type", "string"))));

        FlowLlmNode llm = StudioEngineTestSupport.createFlowLlmNode("llm", llmConf);
        FlowEndNode end =
                FlowEndNode.fromConfigs(
                        "end",
                        Map.of(
                                "responseTemplate",
                                "{{answer}}",
                                "userFields",
                                Map.of(
                                        "inputs",
                                        List.of(Map.of("id", "answer", "type", "string")),
                                        "outputs",
                                        List.of())));

        Workflow flow = new Workflow(new WorkflowCard("wf-end-schema", "t"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "llm", llm, Map.of("userFields", Map.of("query", "${start.query}")), null);
        flow.setEndComp(
                "end", end, Map.of("answer", "${llm.userFields.answer}"), endOutputsSchema);
        flow.addConnection("start", "llm");
        flow.addConnection("llm", "end");

        WorkflowSession session =
                new WorkflowSession("wf-end-schema", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "hi"), session, null);
    }

    private static Object endOutputsSchema(Workflow workflow, String endId) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(endId);
        assertThat(nodeConfig).as("end NodeConfig").isNotNull();
        assertThat(nodeConfig.getIoConfigs()).isNotNull();
        return nodeConfig.getIoConfigs().getOutputsSchema();
    }

    @SuppressWarnings("unchecked")
    private static String endAnswer(WorkflowOutput out) {
        Object result = out.getResult();
        if (!(result instanceof Map<?, ?> m)) {
            return "";
        }
        Object answer = m.get("answer");
        if (answer == null || String.valueOf(answer).isBlank()) {
            Object uf = m.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                answer = um.get("answer");
                if (answer == null) {
                    answer = um.get("result");
                }
            }
        }
        return answer == null ? "" : String.valueOf(answer);
    }

    private static Map<String, Object> minimalLlmIr(boolean declareEndOutputs) {
        Map<String, Object> end = endNode(declareEndOutputs);
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-end-out");
        ir.put("components", List.of(startNode(), llmNode(), end));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source",
                                Map.of("componentId", "node_start"),
                                "target",
                                Map.of("componentId", "node_llm")),
                        Map.of(
                                "source",
                                Map.of("componentId", "node_llm"),
                                "target",
                                Map.of("componentId", "node_end"))));
        assertThat(IrModelMapping.collectModelNames(ir)).isEqualTo(Set.of("gpt-test"));
        return ir;
    }

    private static Map<String, Object> endNode(boolean declareEndOutputs) {
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{result}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(Map.of("id", "result", "type", "string")),
                                "outputs",
                                List.of())));
        end.put("inputs", Map.of("userFields", Map.of("result", "${node_llm.rawOutput}")));
        if (declareEndOutputs) {
            // Official Studio IR often ships placeholder outputs; assembler must still omit them.
            end.put("outputs", Map.of("userFields", Map.of(), "responseContent", ""));
        }
        return end;
    }

    private static Map<String, Object> startNode() {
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

    private static Map<String, Object> llmNode() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("model", Map.of("modelName", "gpt-test", "modelType", "OpenAI"));
        configs.put("deployMode", "cloud");
        configs.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "raw_output", "type", "string"))));
        return Map.of(
                "id",
                "node_llm",
                "type",
                "jiuwen.LLMComponent",
                "configs",
                configs,
                "inputs",
                Map.of("userFields", Map.of("query", "${node_start.userFields.query}")));
    }
}
