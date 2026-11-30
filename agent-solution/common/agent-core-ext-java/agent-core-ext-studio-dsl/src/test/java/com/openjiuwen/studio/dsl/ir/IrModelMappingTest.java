/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Tests for IR model-mapping resolve / bundle overlay.
 *
 * @since 0.1.1
 */
class IrModelMappingTest {
    @Test
    void requireResolvedFailsWhenMissingOrBlank() {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("m1"), "https://api.example", "secret");
        mapping.requireResolved(Set.of("m1"));

        assertThatThrownBy(() -> mapping.requireResolved(Set.of("m1", "m2")))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_MODEL_MAPPING_MISSING"));

        IrModelMapping blankEndpoint =
                new IrModelMapping(
                        Map.of("m1", new IrModelMapping.Entry("m1", "", "k", null)));
        assertThatThrownBy(() -> blankEndpoint.requireResolved(Set.of("m1")))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_MODEL_MAPPING_MISSING"));
    }

    @Test
    void assembleFailsWhenIrHasModelNameWithoutMapping() {
        Map<String, Object> ir = llmIr("gpt-x");
        assertThatThrownBy(() -> StudioIrSdk.loadWorkflow(ir))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_MODEL_MAPPING_MISSING"));
    }

    @Test
    void assembleSucceedsWithFilledMappingAndExposesSessionModelMap() {
        Map<String, Object> ir = llmIr("gpt-x");
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("gpt-x"), "https://llm.local", "k-test");
        IrAssembleResult result =
                StudioIrSdk.loadResult(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("wf")
                                .modelMapping(mapping)
                                .build());
        assertThat(result.workflow()).isNotNull();
        assertThat(result.modelMapping().get("gpt-x").orElseThrow().endpoint()).isEqualTo("https://llm.local");
        Map<String, Object> sessionMap = result.modelMapping().toSessionModelMap();
        Object rowObj = sessionMap.get("gpt-x");
        assertThat(rowObj).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> row = (Map<String, Object>) rowObj;
        assertThat(row).containsEntry("api_base", "https://llm.local").containsEntry("api_key", "k-test");

        Map<String, Object> patch = result.modelMapping().toLlmExtraConfigsState();
        assertThat(patch).containsKey(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY);
        @SuppressWarnings("unchecked")
        Map<String, Object> extra =
                (Map<String, Object>) patch.get(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY);
        assertThat(extra.get(IrModelMapping.SESSION_MODEL_MAP_KEY)).isEqualTo(sessionMap);
    }

    @Test
    void applyToAgentSessionWritesLlmExtraConfigsModelMap() {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("gpt-x"), "https://llm.local", "k-test");
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("sess-model-map", null, null);
        mapping.applyToAgentSession(agent);

        Object raw = agent.getState(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY);
        assertThat(raw).isInstanceOf(Map.class);
        @SuppressWarnings("unchecked")
        Map<String, Object> extra = (Map<String, Object>) raw;
        assertThat(extra).containsKey(IrModelMapping.SESSION_MODEL_MAP_KEY);
        @SuppressWarnings("unchecked")
        Map<String, Object> modelMap =
                (Map<String, Object>) extra.get(IrModelMapping.SESSION_MODEL_MAP_KEY);
        assertThat(modelMap).containsKey("gpt-x");
    }

    @Test
    void collectModelNamesIgnoresRootModelWhenNoAgentInherits() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", "wf-model", "modelType", "openai")));
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node(
                                "node_llm",
                                "jiuwen.LLMComponent",
                                Map.of(
                                        "model",
                                        Map.of(
                                                "modelName",
                                                "node-model",
                                                "modelType",
                                                "openai"))),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        assertThat(IrModelMapping.collectModelNames(ir))
                .containsExactly("node-model")
                .doesNotContain("wf-model");
    }

    @Test
    void collectModelNamesIncludesWorkflowModelAfterPromoteOntoAgent() {
        Map<String, Object> agent = node("node_agent", "jiuwen.LLMReAct", new LinkedHashMap<>());
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put(
                "configs",
                Map.of("model", Map.of("modelName", "wf-model", "modelType", "openai")));
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        agent,
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        assertThat(IrModelMapping.collectModelNames(ir)).doesNotContain("wf-model");
        IrWorkflowAssembler.promoteWorkflowModelToAgentNodes(ir);
        assertThat(IrModelMapping.collectModelNames(ir)).contains("wf-model");
    }

    @Test
    void resolveModelMapFallsBackToAgentParentWhenWorkflowGlobalEmpty() {
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(Set.of("gpt-x"), "https://llm.local", "k-test");
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("sess-fallback", null, null);
        mapping.applyToAgentSession(agent);

        com.openjiuwen.core.session.internal.WorkflowSession workflow =
                new com.openjiuwen.core.session.internal.WorkflowSession(
                        "wf",
                        agent.getInner(),
                        agent.getSessionId(),
                        com.openjiuwen.core.session.state.InMemoryState.create(),
                        null);
        com.openjiuwen.core.session.internal.NodeSession node =
                new com.openjiuwen.core.session.internal.NodeSession(workflow, "llm1", "jiuwen.llm");
        com.openjiuwen.core.session.NodeSessionApi nodeSession =
                new com.openjiuwen.core.session.NodeSessionApi(node);

        assertThat(nodeSession.getGlobalState(IrModelMapping.SESSION_LLM_EXTRA_CONFIGS_KEY)).isNull();
        Map<String, Object> resolved =
                com.openjiuwen.studio.dsl.util.StudioSessionModelMaps.resolveModelMap(nodeSession);
        assertThat(resolved).containsKey("gpt-x");
    }

    @Test
    void loadFromBundleMergesHostOverlay(@TempDir Path bundle) throws Exception {
        Map<String, Object> ir = llmIr("studio-model-a");
        Path irFile = bundle.resolve("ir").resolve("wf.json");
        Files.createDirectories(irFile.getParent());
        Files.writeString(
                irFile,
                new ObjectMapper().writeValueAsString(ir),
                StandardCharsets.UTF_8);

        String mappingJson =
                """
                {
                  "schemaVersion": "1",
                  "workflowVersion": "0.6.0",
                  "models": {
                    "studio-model-a": { "endpoint": "", "apiKey": "" }
                  }
                }
                """;
        Files.writeString(bundle.resolve("model-mapping.json"), mappingJson, StandardCharsets.UTF_8);
        Files.writeString(
                bundle.resolve("manifest.json"),
                """
                {
                  "irPathToLocal": { "k": "ir/wf.json" },
                  "modelMapping": "model-mapping.json"
                }
                """,
                StandardCharsets.UTF_8);

        assertThatThrownBy(() -> StudioIrSdk.loadFromBundle(bundle, "ir/wf.json"))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> assertThat(ex.code()).isEqualTo("IR_MODEL_MAPPING_MISSING"));

        IrModelMapping overlay =
                IrModelMapping.filledPlaceholders(
                        Set.of("studio-model-a"), "https://filled", "filled-key");
        IrAssembleResult result = StudioIrSdk.loadFromBundleResult(bundle, "ir/wf.json", overlay);
        assertThat(result.modelMapping().get("studio-model-a").orElseThrow().apiKey()).isEqualTo("filled-key");
        assertThat(result.workflow()).isNotNull();
    }

    @Test
    void loadFromBundleRejectsPathEscape(@TempDir Path bundle) throws Exception {
        Map<String, Object> ir = llmIr("studio-model-a");
        Path irFile = bundle.resolve("ir").resolve("wf.json");
        Files.createDirectories(irFile.getParent());
        Files.writeString(irFile, new ObjectMapper().writeValueAsString(ir), StandardCharsets.UTF_8);
        Files.writeString(
                bundle.resolve("manifest.json"),
                """
                {
                  "irPathToLocal": { "k": "../outside.json" },
                  "modelMapping": "../outside-mapping.json"
                }
                """,
                StandardCharsets.UTF_8);

        assertThatThrownBy(() -> StudioIrSdk.loadFromBundle(bundle, "../outside.json"))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("IR_INVALID");
                            assertThat(ex.getMessage()).contains("escapes bundle");
                        });

        assertThatThrownBy(() -> StudioIrSdk.loadFromBundle(bundle, "k"))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("IR_INVALID");
                            assertThat(ex.getMessage()).contains("escapes bundle");
                        });
    }

    @Test
    void loadFromBundleRejectsChildSymlinkEscape(@TempDir Path tmp) throws Exception {
        Path bundle = tmp.resolve("bundle");
        Files.createDirectories(bundle.resolve("ir"));

        Map<String, Object> childIr = startEndIr("child-wf");
        Path outside = tmp.resolve("outside-child.json");
        Files.writeString(outside, new ObjectMapper().writeValueAsString(childIr), StandardCharsets.UTF_8);

        Path link = bundle.resolve("ir").resolve("child_link.json");
        try {
            Files.createSymbolicLink(link, outside.toAbsolutePath());
        } catch (UnsupportedOperationException | IOException e) {
            org.junit.jupiter.api.Assumptions.assumeTrue(false, "symlink not supported: " + e);
        }

        String childRef = "workflow/ir/child/child.json";
        Map<String, Object> parentIr = parentWithSub("parent-wf", "child-wf", childRef);
        Path parentFile = bundle.resolve("ir").resolve("parent.json");
        Files.writeString(
                parentFile, new ObjectMapper().writeValueAsString(parentIr), StandardCharsets.UTF_8);
        Files.writeString(
                bundle.resolve("manifest.json"),
                """
                {
                  "irPathToLocal": {
                    "workflow/ir/child/child.json": "ir/child_link.json"
                  }
                }
                """,
                StandardCharsets.UTF_8);

        assertThatThrownBy(() -> StudioIrSdk.loadFromBundle(bundle, "ir/parent.json"))
                .isInstanceOfSatisfying(
                        IrAssembleException.class,
                        ex -> {
                            assertThat(ex.code()).isEqualTo("IR_INVALID");
                            assertThat(ex.getMessage()).contains("escapes bundle");
                        });
    }

    private static Map<String, Object> startEndIr(String workflowId) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", workflowId);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", "node_end"))));
        return ir;
    }

    private static Map<String, Object> parentWithSub(String id, String childId, String path) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", id);
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node(
                                "node_sub",
                                "jiuwen.subWorkflow",
                                Map.of("reference", Map.of("path", path, "id", childId))),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", "node_sub")),
                        Map.of(
                                "source", Map.of("componentId", "node_sub"),
                                "target", Map.of("componentId", "node_end"))));
        return ir;
    }

    private static Map<String, Object> llmIr(String modelName) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("workflowId", "wf");
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        node(
                                "node_llm",
                                "jiuwen.LLMComponent",
                                Map.of("model", Map.of("modelName", modelName, "modelType", "openai"))),
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source", Map.of("componentId", "node_start"),
                                "target", Map.of("componentId", "node_llm")),
                        Map.of(
                                "source", Map.of("componentId", "node_llm"),
                                "target", Map.of("componentId", "node_end"))));
        return ir;
    }

    private static Map<String, Object> node(String id, String type, Map<String, Object> configs) {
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
}
