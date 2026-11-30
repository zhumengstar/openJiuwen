/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.openjiuwen.studio.dsl.testsupport.TestSessions;
import com.openjiuwen.core.workflow.ComponentExecutable;
import com.openjiuwen.studio.dsl.exec.NodeExecutionException;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentConfig;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentEngine;
import com.openjiuwen.studio.dsl.model.NodeCauseCode;
import com.openjiuwen.studio.dsl.nodes.FlowAgentNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Java port of mock paths from {@code test_flow_agent.py} via {@link FlowAgentEngine}.
 *
 * @since 2026-08-26
 */

class WorkflowNodeAgentCasesTest {
    private AtomicReference<Map<String, Object>> lastInputs;

    @BeforeEach
    void setUp() {
        lastInputs = new AtomicReference<>();
        StudioEngineTestSupport.installFlowAgent(new FlowAgentEngine.ReactBridge() {
            @Override
            public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                lastInputs.set(new LinkedHashMap<>(mappedInputs));
                return Map.of("output", "Agent response", "result_type", "answer");
            }

            /**
             * stream.
             *
             * @param mappedInputs mappedInputs
             * @return result
             * @since 0.1.0
             */

            @Override
            public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                return List.<Object>of(Map.of("output", "stream")).iterator();
            }
        });
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }
    @SuppressWarnings("unchecked")
    private static Map<String, Object> uf(Object invokeOut) {
        Map<String, Object> out = (Map<String, Object>) invokeOut;
        return (Map<String, Object>) out.get("userFields");
    }

    private static Map<String, Object> agentConf() {
        Map<String, Object> conf = new LinkedHashMap<>();
        conf.put("strategy_name", "ReAct");
        conf.put("max_iteration", 5);
        conf.put("system_prompt", "You are a helpful assistant");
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
        return conf;
    }

    @Nested
    class HandlerPath {
        @Test
        void invokePutsOutputInUserFields() {
            ComponentExecutable exec =
                    StudioEngineTestSupport.createFlowAgentNode(
                            "agent", agentConf(), StudioEngineTestSupport.context("wf").toolRegistry());
            Map<String, Object> fields =
                    uf(
                            exec.invoke(
                                    Map.of("userFields", Map.of("query", "What's the weather today?")),
                                    com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                    new com.openjiuwen.studio.dsl.testsupport.StubModelContext()));
            assertThat(fields).containsEntry("output", "Agent response");
            assertThat(lastInputs.get()).containsEntry("query", "What's the weather today?");
        }

        @Test
        void aliasFlowAgent() {
            ComponentExecutable exec =
                    StudioEngineTestSupport.createFlowAgentNode(
                            "a", agentConf(), StudioEngineTestSupport.context("wf").toolRegistry());
            assertThat(
                            uf(
                                    exec.invoke(
                                            Map.of("userFields", Map.of("query", "hi")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext())))
                    .containsEntry("output", "Agent response");
        }

        @Test
        void invalidStrategySurfaces() {
            StudioEngineTestSupport.clear();
            Map<String, Object> conf = agentConf();
            conf.put("strategy_name", "Other");
            ComponentExecutable exec =
                    FlowAgentNode.fromConfigs("a", conf, StudioEngineTestSupport.context("wf").toolRegistry());
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("query", "q")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .hasMessageContaining("ReAct");
        }

        @Test
        void emptyAgentIdAndUrl_surfacesNodeConfigInvalid() {
            StudioEngineTestSupport.clear();
            Map<String, Object> conf = new LinkedHashMap<>();
            conf.put("agentId", "");
            conf.put("url", "");
            ComponentExecutable exec =
                    FlowAgentNode.fromConfigs("agent", conf, StudioEngineTestSupport.context("wf").toolRegistry());
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("query", "q")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(e -> {
                        if (!(e instanceof NodeExecutionException ne)) {
                            throw new AssertionError("expected NodeExecutionException");
                        }
                        assertThat(ne.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
                        assertThat(ne.getMessage()).contains("agentId").contains("url").contains("llm_config");
                    });
        }

        @Test
        void missingLlmAndRemote_surfacesNodeConfigInvalid() {
            StudioEngineTestSupport.clear();
            ComponentExecutable exec =
                    FlowAgentNode.fromConfigs("agent", Map.of(), StudioEngineTestSupport.context("wf").toolRegistry());
            assertThatThrownBy(
                            () ->
                                    exec.invoke(
                                            Map.of("userFields", Map.of("query", "q")),
                                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext()))
                    .isInstanceOf(NodeExecutionException.class)
                    .satisfies(e -> {
                        if (!(e instanceof NodeExecutionException ne)) {
                            throw new AssertionError("expected NodeExecutionException");
                        }
                        assertThat(ne.causeCode()).isEqualTo(NodeCauseCode.NODE_CONFIG_INVALID);
                        assertThat(ne.nodeType()).isEqualTo(FlowAgentNode.IR_TYPE);
                        assertThat(ne.getMessage()).contains("missing required config");
                    });
        }

        @Test
        void remoteAgentIdAndUrl_allowsInitWithoutLlm() {
            // Config gate only: agentId+url is an accepted alternative to llm_config.
            Map<String, Object> conf = Map.of("agentId", "peer-1", "url", "http://127.0.0.1:9/a2a");
            FlowAgentConfig cfg = FlowAgentConfig.from("agent", conf);
            assertThat(cfg.agentId()).isEqualTo("peer-1");
            assertThat(cfg.url()).isEqualTo("http://127.0.0.1:9/a2a");
        }

        @Test
        void reactErrorSurfacesAsErrorPayload() {
            StudioEngineTestSupport.clear();
            StudioEngineTestSupport.installFlowAgent(new FlowAgentEngine.ReactBridge() {
                @Override
                public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                    throw new IllegalStateException("boom");
                }

                /**
                 * stream.
                 *
                 * @param mappedInputs mappedInputs
                 * @return result
                 * @since 0.1.0
                 */

                @Override
                public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                    return List.of().iterator();
                }
            });
            ComponentExecutable exec =
                    StudioEngineTestSupport.createFlowAgentNode(
                            "agent", agentConf(), StudioEngineTestSupport.context("wf").toolRegistry());
            @SuppressWarnings("unchecked")
            Map<String, Object> out =
                    (Map<String, Object>) exec.invoke(
                            Map.of("userFields", Map.of("query", "q")),
                            com.openjiuwen.studio.dsl.testsupport.TestSessions.node(),
                            new com.openjiuwen.studio.dsl.testsupport.StubModelContext());
            // L1#8 / oracle: exception path returns flat {output, result_type}, not userFields.
            assertThat(out).doesNotContainKey("userFields");
            assertThat(out).containsEntry("result_type", "error");
            assertThat(String.valueOf(out.get("output"))).contains("boom");
        }
    }
}
