/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.openjiuwen.core.foundation.llm.schema.ModelClientConfig;
import com.openjiuwen.core.workflow.WorkflowComponent;
import com.openjiuwen.studio.dsl.intentdetection.IntentDetectionConfig;
import com.openjiuwen.studio.dsl.nodes.FlowAgentNode;
import com.openjiuwen.studio.dsl.nodes.FlowQuestionerNode;
import com.openjiuwen.studio.dsl.util.StudioModelConfigs;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IR assemble compatibility regressions (Agent alias, model_map provider fallback, Card
 * description/version, IntentDetection kg nulls, Questioner without inline apiKey).
 *
 * @since 0.1.1
 */
class IrAssembleCompatRegressionTest {
    @Test
    void acceptsLlmReActAgentAlias() {
        assertThat(IrComponentFactory.isSupportedType("jiuwen.LLMReAct")).isTrue();
        WorkflowComponent agent =
                IrComponentFactory.createSimple(
                        "a1",
                        "jiuwen.LLMReAct",
                        Map.of(),
                        IrAssembleContext.builder().workflowId("wf").build());
        assertThat(agent).isInstanceOf(FlowAgentNode.class);
    }

    @Test
    void modelMapFallsBackToNodeModelType() {
        Map<String, Object> modelMap = Map.of(
                "m1",
                Map.of("endpoint", "https://example.invalid/v1", "apiKey", "k"));
        ModelClientConfig cfg = StudioModelConfigs.resolveClient(
                "m1", "openai", Map.of(), modelMap, IllegalStateException::new);
        // core 0.1.17 ProviderType 归一化：小写 "openai" → 规范名 "OpenAI"
        assertThat(cfg.getClientProvider()).isEqualTo("OpenAI");
    }

    @Test
    void intentDetectionAllowsNullKgFileIds() {
        Map<String, Object> kg = new HashMap<>();
        kg.put("file_ids", null);
        kg.put("scope", "faq");
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("kg", kg);
        // L1#24: branches required; this case only asserts null kg.file_ids is stripped.
        configs.put("branches", List.of(Map.of("name", "default", "description", "d")));
        assertThatCode(() -> IntentDetectionConfig.fromNodeConfigs(configs)).doesNotThrowAnyException();
        IntentDetectionConfig cfg = IntentDetectionConfig.fromNodeConfigs(configs);
        assertThat(cfg.kgConfig()).doesNotContainKey("file_ids");
        assertThat(cfg.kgConfig()).containsEntry("scope", "faq");
    }

    @Test
    void questionerAssemblesWithoutInlineApiKey() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put(
                "model",
                Map.of("modelName", "mid-1", "modelType", "openai", "hyperParameters", Map.of("temperature", 0.1)));
        configs.put("questionContent", "q?");
        assertThatCode(() -> FlowQuestionerNode.fromConfigs("q1", configs)).doesNotThrowAnyException();
    }

    @Test
    void createWorkflowWritesCardDescriptionAndVersion() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowId", "wf-card");
        ir.put("workflowName", "CardFlow");
        ir.put("workflowVersion", "0.6.0");
        ir.put("description", "desc-from-ir");
        ir.put(
                "components",
                List.of(
                        Map.of("id", "node_start", "type", "jiuwen.start", "configs", Map.of()),
                        Map.of(
                                "id",
                                "node_end",
                                "type",
                                "jiuwen.end",
                                "configs",
                                Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(Map.of(
                        "source", Map.of("componentId", "node_start"),
                        "target", Map.of("componentId", "node_end"))));
        IrAssembleResult result =
                StudioIrSdk.loadResult(ir, IrAssembleContext.builder().workflowId("wf-card").build());
        assertThat(result.workflow().getCard().getDescription()).isEqualTo("desc-from-ir");
        assertThat(result.workflow().getCard().getVersion()).isEqualTo("0.6.0");
    }

    @Test
    void promoteCopiesWorkflowModelOntoLlmReActNode() {
        Map<String, Object> agent = new LinkedHashMap<>();
        agent.put("id", "node_agent_a");
        agent.put("type", "jiuwen.LLMReAct");
        agent.put("configs", new LinkedHashMap<>());
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", "wf-model", "modelType", "openai")));
        ir.put("components", List.of(agent));
        IrWorkflowAssembler.promoteWorkflowModelToAgentNodes(ir);
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) agent.get("configs");
        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) cfg.get("model");
        assertThat(model).containsEntry("modelName", "wf-model").containsEntry("modelType", "openai");
    }

    @Test
    void ensureLlm_injectsWorkflowModelWhenNodeModelMissing() {
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("id", "node_llm");
        llm.put("type", "jiuwen.llm");
        llm.put("configs", new LinkedHashMap<>(Map.of("templateContent", List.of())));
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", "wf-llm", "modelType", "openai")));
        ir.put("components", List.of(llm));
        IrWorkflowAssembler.ensureLlmNodeModels(ir);
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) llm.get("configs");
        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) cfg.get("model");
        assertThat(model).containsEntry("modelName", "wf-llm").containsEntry("modelType", "openai");
    }

    @Test
    void ensureLlm_nestsFlatModelFieldsWhenNoWorkflowModel() {
        Map<String, Object> cfgIn = new LinkedHashMap<>();
        cfgIn.put("modelName", "flat-model");
        cfgIn.put("modelType", "chat");
        cfgIn.put("hyperParameters", Map.of("temperature", 0.2));
        cfgIn.put("extension", Map.of("api_key", "k"));
        cfgIn.put("templateContent", List.of());
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("id", "node_llm");
        llm.put("type", "jiuwen.LLMComponent");
        llm.put("configs", cfgIn);
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("configs", Map.of());
        ir.put("components", List.of(llm));
        IrWorkflowAssembler.ensureLlmNodeModels(ir);
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) llm.get("configs");
        assertThat(cfg).doesNotContainKeys("modelName", "modelType", "hyperParameters", "extension");
        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) cfg.get("model");
        assertThat(model)
                .containsEntry("modelName", "flat-model")
                .containsEntry("modelType", "chat")
                .containsEntry("hyperParameters", Map.of("temperature", 0.2))
                .containsEntry("extension", Map.of("api_key", "k"));
    }

    @Test
    void ensureLlm_doesNotOverwriteExistingNodeModel() {
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("id", "node_llm");
        llm.put("type", "jiuwen.llm");
        llm.put(
                "configs",
                new LinkedHashMap<>(
                        Map.of("model", Map.of("modelName", "node-model", "modelType", "openai"))));
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", "wf-model", "modelType", "openai")));
        ir.put("components", List.of(llm));
        IrWorkflowAssembler.ensureLlmNodeModels(ir);
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) llm.get("configs");
        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) cfg.get("model");
        assertThat(model).containsEntry("modelName", "node-model");
    }

    @Test
    void assemble_llmWithoutNodeModelUsesWorkflowModel() {
        Map<String, Object> llm = llmComponentWithoutNodeModel();
        Map<String, Object> ir = linearStartLlmEndIr(llm, "wf-h4", "wf-h4-model");
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        java.util.Set.of("wf-h4-model"), "https://llm.local", "k");
        assertThatCode(
                        () ->
                                StudioIrSdk.loadWorkflow(
                                        ir,
                                        IrAssembleContext.builder()
                                                .workflowId("wf-h4")
                                                .modelMapping(mapping)
                                                .build()))
                .doesNotThrowAnyException();
        @SuppressWarnings("unchecked")
        Map<String, Object> cfg = (Map<String, Object>) llm.get("configs");
        @SuppressWarnings("unchecked")
        Map<String, Object> model = (Map<String, Object>) cfg.get("model");
        assertThat(model).containsEntry("modelName", "wf-h4-model");
    }

    private static Map<String, Object> llmComponentWithoutNodeModel() {
        Map<String, Object> llmCfg = new LinkedHashMap<>();
        llmCfg.put(
                "templateContent",
                List.of(Map.of("role", "user", "content", "hi")));
        llmCfg.put("responseFormat", Map.of("type", "text"));
        llmCfg.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "raw_output", "type", "string"))));
        Map<String, Object> llm = new LinkedHashMap<>();
        llm.put("id", "node_llm");
        llm.put("type", "jiuwen.llm");
        llm.put("configs", llmCfg);
        llm.put("inputs", Map.of());
        llm.put("outputs", Map.of());
        return llm;
    }

    private static Map<String, Object> linearStartLlmEndIr(
            Map<String, Object> llm, String workflowId, String modelName) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", workflowId);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", modelName, "modelType", "openai")));
        ir.put(
                "components",
                List.of(
                        stubComponent("node_start", "jiuwen.start"),
                        llm,
                        stubComponent("node_end", "jiuwen.end")));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_llm"),
                        edge("node_llm", "node_end")));
        return ir;
    }

    private static Map<String, Object> stubComponent(String id, String type) {
        Map<String, Object> configs = new LinkedHashMap<>();
        if ("jiuwen.end".equals(type)) {
            // L1#1 / oracle: End responseTemplate min_length=1 at assemble time.
            configs.put("responseTemplate", "{{result}}");
        }
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("configs", configs);
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> edge(String src, String tgt) {
        return Map.of(
                "source", Map.of("componentId", src), "target", Map.of("componentId", tgt));
    }
}
