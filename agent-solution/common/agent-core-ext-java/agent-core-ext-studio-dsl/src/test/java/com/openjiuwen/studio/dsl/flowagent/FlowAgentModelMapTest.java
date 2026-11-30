/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.flowagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.core.session.internal.NodeSession;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.ir.IrModelMapping;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * FEAT-031 ISSUE L: LLMReAct / FlowAgent consumes session {@code model_map}.
 *
 * @since 0.1.2
 */
class FlowAgentModelMapTest {
    private static final String MODEL = "studio-agent-model";

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installFlowAgent(new FlowAgentEngine.ReactBridge() {
            @Override
            public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                return Map.of("output", "ok", "result_type", "answer");
            }

            @Override
            public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                return List.of().iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void fromAcceptsModelNameWithoutLlmConfig() {
        FlowAgentConfig cfg = FlowAgentConfig.from("a1", studioModelConfigs());
        assertThat(cfg.llmConfig()).containsEntry("model_name", MODEL).containsEntry("modelType", "openai");
        assertThat(cfg.requiresSessionModelMap()).isTrue();
    }

    @Test
    void fromExplicitLlmConfigWithoutEndpointRequiresSessionMap() {
        FlowAgentConfig cfg = FlowAgentConfig.from("a1", explicitLlmConfig());
        assertThat(cfg.llmConfig()).containsEntry("model_name", "gpt-4");
        assertThat(cfg.requiresSessionModelMap()).isTrue();
    }

    @Test
    void fromExplicitLlmConfigWithEndpointDoesNotRequireSessionMap() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put(
                "llm_config",
                Map.of(
                        "model_name",
                        "gpt-4",
                        "model_provider",
                        "openai",
                        "api_base",
                        "http://127.0.0.1:9",
                        "api_key",
                        "local"));
        FlowAgentConfig cfg = FlowAgentConfig.from("a1", conf);
        assertThat(cfg.requiresSessionModelMap()).isFalse();
    }

    @Test
    void fromWithoutModelStillRequiresLlmConfig() {
        assertThatThrownBy(() -> FlowAgentConfig.from("a1", Map.of("strategy_name", "ReAct")))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("missing required config")
                .hasMessageContaining("llm_config");
    }

    @Test
    void invokeWithoutMappingFailsAsMappingMissing() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("a1", studioModelConfigs());
        assertThatThrownBy(
                        () ->
                                engine.invoke(
                                        Map.of("userFields", Map.of("query", "hi")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOfSatisfying(
                        NodeExecutionException.class,
                        ex -> {
                            assertThat(ex.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
                            assertThat(ex.getMessage()).contains("model_map");
                            assertThat(ex.getMessage()).doesNotContain("agentId");
                        });
    }

    @Test
    void invokeResolvesEndpointFromSessionModelMap() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("a1", studioModelConfigs());
        engine.invoke(Map.of("userFields", Map.of("query", "hi")), sessionWithMapping(), null);
        Map<String, Object> llm = engine.config().llmConfig();
        assertThat(llm).containsEntry("api_base", "https://agent.canary").containsEntry("api_key", "ak");
        assertThat(llm.get("model_provider").toString()).containsIgnoringCase("openai");
        assertThat(llm.get("model_client_config"))
                .as("ReActAgent requires nested model_client_config for real HTTP")
                .isInstanceOf(Map.class);
    }

    @Test
    void invokeExplicitLlmConfigWithoutMapFails() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("a1", explicitLlmConfig());
        assertThatThrownBy(
                        () ->
                                engine.invoke(
                                        Map.of("userFields", Map.of("query", "hi")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOf(NodeExecutionException.class)
                .hasMessageContaining("model_map");
    }

    @Test
    void invokeExplicitLlmConfigResolvesSessionModelMap() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("llm_config", Map.of("model_name", MODEL, "model_provider", "openai"));
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("a1", conf);
        engine.invoke(Map.of("userFields", Map.of("query", "hi")), sessionWithMapping(), null);
        Map<String, Object> llm = engine.config().llmConfig();
        assertThat(llm).containsEntry("api_base", "https://agent.canary").containsEntry("api_key", "ak");
        assertThat(llm.get("model_client_config")).isInstanceOf(Map.class);
    }

    @Test
    void fromAcceptsModelAsStringIdentity() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("model", MODEL);
        FlowAgentConfig cfg = FlowAgentConfig.from("node_agent_a", conf);
        assertThat(cfg.llmConfig()).containsEntry("model_name", MODEL);
        assertThat(cfg.requiresSessionModelMap()).isTrue();
    }

    @Test
    void fromAcceptsModelIdWithoutModelName() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("model", Map.of("id", MODEL, "modelType", "openai"));
        FlowAgentConfig cfg = FlowAgentConfig.from("node_agent_a", conf);
        assertThat(cfg.llmConfig()).containsEntry("model_name", MODEL).containsEntry("modelType", "openai");
        assertThat(cfg.requiresSessionModelMap()).isTrue();
    }

    @Test
    void fromAcceptsModelConfigKey() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("modelConfig", Map.of("modelName", MODEL, "modelType", "openai"));
        FlowAgentConfig cfg = FlowAgentConfig.from("node_agent_a", conf);
        assertThat(cfg.llmConfig()).containsEntry("model_name", MODEL);
        assertThat(cfg.requiresSessionModelMap()).isTrue();
    }

    @Test
    void fromAcceptsLocalExtensionWithoutModelName() {
        FlowAgentConfig cfg = FlowAgentConfig.from("node_agent_a", localExtensionConfigs());
        assertThat(cfg.llmConfig())
                .containsEntry("api_base", "https://local.canary")
                .containsEntry("api_key", "local-ak");
        assertThat(cfg.requiresSessionModelMap()).isFalse();
    }

    @Test
    void invokeLocalExtensionWithoutMapSucceeds() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("node_agent_a", localExtensionConfigs());
        Map<String, Object> out =
                engine.invoke(
                        Map.of("userFields", Map.of("query", "hi")),
                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("output", "ok");
        assertThat(engine.config().llmConfig()).containsEntry("api_base", "https://local.canary");
    }

    @Test
    void invokeStringModelResolvesFromSessionModelMap() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("model", MODEL);
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("node_agent_a", conf);
        engine.invoke(Map.of("userFields", Map.of("query", "hi")), sessionWithMapping(), null);
        Map<String, Object> llm = engine.config().llmConfig();
        assertThat(llm).containsEntry("api_base", "https://agent.canary").containsEntry("api_key", "ak");
    }

    @Test
    void fromAcceptsLocalModelBlockWithoutModelName() {
        FlowAgentConfig cfg = FlowAgentConfig.from("node_agent_a", localModelBlockNoName());
        assertThat(cfg.requiresSessionModelMap()).isTrue();
        assertThat(cfg.llmConfig()).containsEntry("modelType", "openai");
    }

    @Test
    void invokeLocalModelBlockWithoutMappingFailsAsMappingMissing() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("node_agent_a", localModelBlockNoName());
        assertThatThrownBy(
                        () ->
                                engine.invoke(
                                        Map.of("userFields", Map.of("query", "hi")),
                                        com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                        new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                .isInstanceOfSatisfying(
                        NodeExecutionException.class,
                        ex -> {
                            assertThat(ex.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
                            assertThat(ex.getMessage()).contains("model_map");
                            assertThat(ex.getMessage()).doesNotContain("agentId");
                        });
    }

    @Test
    void invokeLocalModelBlockResolvesSingleEntryModelMap() {
        FlowAgentEngine engine = StudioEngineTestSupport.createFlowAgent("node_agent_a", localModelBlockNoName());
        engine.invoke(Map.of("userFields", Map.of("query", "hi")), sessionWithMapping(), null);
        Map<String, Object> llm = engine.config().llmConfig();
        assertThat(llm)
                .containsEntry("api_base", "https://agent.canary")
                .containsEntry("api_key", "ak")
                .containsEntry("model_name", MODEL);
    }

    /**
     * Studio Agent export shape: {@code configs.model.modelName} only.
     *
     * @return node configs
     */
    private static Map<String, Object> studioModelConfigs() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("model", Map.of("modelName", MODEL, "modelType", "openai"));
        return conf;
    }

    /**
     * Studio export with local {@code configs.model} but no {@code modelName} (SIT e2 shape).
     *
     * @return node configs
     */
    private static Map<String, Object> localModelBlockNoName() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put(
                "model",
                Map.of(
                        "modelType",
                        "openai",
                        "extension",
                        Map.of("safetyBarrier", false),
                        "hyperParameters",
                        Map.of("temperature", 0.5)));
        return conf;
    }

    /**
     * SIT-style local model block: extension endpoint, no {@code modelName}.
     *
     * @return node configs
     */
    private static Map<String, Object> localExtensionConfigs() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put(
                "model",
                Map.of(
                        "modelType",
                        "openai",
                        "extension",
                        Map.of("api_base", "https://local.canary", "api_key", "local-ak")));
        return conf;
    }

    /**
     * Legacy mock / Python-parity shape: explicit {@code llm_config.model_name} only.
     *
     * @return node configs
     */
    private static Map<String, Object> explicitLlmConfig() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("llm_config", Map.of("model_name", "gpt-4", "model_provider", "openai"));
        return conf;
    }

    /**
     * Node session whose Agent parent holds {@code llm_extra_configs.model_map}.
     *
     * @return node session
     */
    private static NodeSessionApi sessionWithMapping() {
        com.openjiuwen.core.session.AgentSession agent =
                new com.openjiuwen.core.session.AgentSession("agent-l", null, null);
        IrModelMapping.filledPlaceholders(Set.of(MODEL), "https://agent.canary", "ak")
                .applyToAgentSession(agent);
        WorkflowSession workflow =
                new WorkflowSession("wf-l", agent.getInner(), agent.getSessionId(), InMemoryState.create(), null);
        return new NodeSessionApi(new NodeSession(workflow, "a1", "jiuwen.agent"));
    }
}
