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
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Parity for the End-component {@code #end_} input injection: Python
 * {@code IRConverter._create_component/_add_component} merges End {@code outputs.userFields}
 * references into the inputs schema with the {@code #end_} prefix so
 * {@code FlowEndEngine.mapEndPrefixed} lifts declared fields (e.g. the intent workflow's
 * {@code intent_id}) into the end frame {@code user_fields} (#439).
 *
 * @since 0.1.3
 */
class IrEndOutputsDeclarationParityTest {
    private static final String LLM_TEXT = "2";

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
    void endOutputsUserFieldsLiftedIntoEndFrameViaEndPrefix() throws Exception {
        // Demo intent workflow shape (62e729c3): End inputs.userFields is empty and the
        // intent_id reference lives only in outputs.userFields.
        Map<String, Object> ir = minimalLlmIr(Map.of(), Map.of("intent_id", "${node_llm.userFields.answer}"));
        Workflow workflow = assemble(ir);

        Object endInputs = endInputsSchema(workflow, "node_end");
        assertThat(endInputs).isInstanceOf(Map.class);
        assertThat(endUserFieldsMap(endInputs))
                .containsEntry("#end_intent_id", "${node_llm.userFields.answer}");

        WorkflowOutput out = invoke(workflow);
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(endUserField(out, "intent_id")).isEqualTo(LLM_TEXT);
    }

    @Test
    void endOutputsMergedIntoListShapedUserFields() throws Exception {
        // Oracle also handles list-shaped inputs.userFields (appends "#end_" keys).
        Map<String, Object> ir = minimalLlmIr(Map.of(), Map.of("intent_id", "${node_llm.userFields.answer}"));
        ir = withEndInputs(ir, List.of("result"));
        Workflow workflow = assemble(ir);

        Object endInputs = endInputsSchema(workflow, "node_end");
        assertThat(userFieldsOf(endInputs))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.LIST)
                .contains("result", "#end_intent_id");
    }

    @Test
    void endWithoutOutputsDeclarationKeepsInputsUnchanged() throws Exception {
        Map<String, Object> ir = minimalLlmIr(Map.of("result", "${node_llm.userFields.answer}"), null);
        Workflow workflow = assemble(ir);

        Object endInputs = endInputsSchema(workflow, "node_end");
        assertThat(endUserFieldsMap(endInputs))
                .containsEntry("result", "${node_llm.userFields.answer}")
                .doesNotContainKey("#end_intent_id");
    }

    private static Workflow assemble(Map<String, Object> ir) {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("wf-end-decl")
                        .buildContext(StudioEngineTestSupport.context("wf-end-decl"))
                        .modelMapping(mapping)
                        .build());
    }

    private static WorkflowOutput invoke(Workflow workflow) {
        WorkflowSession session =
                new WorkflowSession("wf-end-decl", null, null, InMemoryState.create(), null);
        return workflow.invoke(Map.of("query", "hi"), session, null);
    }

    private static Object endInputsSchema(Workflow workflow, String endId) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(endId);
        assertThat(nodeConfig).as("end NodeConfig").isNotNull();
        assertThat(nodeConfig.getIoConfigs()).isNotNull();
        Object schema = nodeConfig.getIoConfigs().getInputsSchema();
        if (schema instanceof com.openjiuwen.core.workflow.SchemaOrTransformer wrapped) {
            assertThat(wrapped.isSchema()).as("end inputs schema (not transformer)").isTrue();
            return wrapped.getSchema();
        }
        return schema;
    }

    private static Object userFieldsOf(Object inputsSchema) {
        assertThat(inputsSchema).isInstanceOf(Map.class);
        Object userFields = ((Map<?, ?>) inputsSchema).get("userFields");
        assertThat(userFields).isNotNull();
        return userFields;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> endUserFieldsMap(Object inputsSchema) {
        return (Map<String, Object>) userFieldsOf(inputsSchema);
    }

    @SuppressWarnings("unchecked")
    private static String endUserField(WorkflowOutput out, String key) {
        Object result = out.getResult();
        if (!(result instanceof Map<?, ?> m)) {
            return "";
        }
        Object value = m.get(key);
        if (value == null && m.get("userFields") instanceof Map<?, ?> um) {
            value = um.get(key);
        }
        return value == null ? "" : String.valueOf(value);
    }

    private static Map<String, Object> minimalLlmIr(
            Map<String, Object> endInputsUserFields, Map<String, Object> endOutputsUserFields) {
        Map<String, Object> end = endNode(endInputsUserFields, endOutputsUserFields);
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-end-decl");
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> withEndInputs(Map<String, Object> ir, List<String> listUserFields) {
        // Replace the end node's inputs.userFields with a list shape for the list-branch case.
        List<Map<String, Object>> components = new ArrayList<>();
        for (Object compObj : (List<?>) ir.get("components")) {
            Map<String, Object> comp = (Map<String, Object>) compObj;
            if ("node_end".equals(comp.get("id"))) {
                Map<String, Object> replaced = new LinkedHashMap<>(comp);
                replaced.put("inputs", Map.of("userFields", listUserFields));
                components.add(replaced);
            } else {
                components.add(comp);
            }
        }
        Map<String, Object> replaced = new LinkedHashMap<>(ir);
        replaced.put("components", components);
        return replaced;
    }

    private static Map<String, Object> endNode(
            Map<String, Object> inputsUserFields, Map<String, Object> outputsUserFields) {
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{intent_id}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(Map.of("id", "intent_id", "type", "string")),
                                "outputs",
                                List.of())));
        end.put("inputs", Map.of("userFields", inputsUserFields));
        if (outputsUserFields != null) {
            end.put("outputs", Map.of("userFields", outputsUserFields));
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
        configs.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://localhost")));
        configs.put("deployMode", "cloud");
        configs.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "answer", "type", "string"))));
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
