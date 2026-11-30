/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.openjiuwen.core.context.ModelContext;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.NodeSessionApi;
import com.openjiuwen.studio.dsl.config.StudioDslNodeProperties;
import com.openjiuwen.studio.dsl.exec.NodeBuildContext;
import com.openjiuwen.studio.dsl.exec.WorkflowVariableScope;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;
import com.openjiuwen.studio.dsl.nodes.FlowSetVariableNode;
import com.openjiuwen.studio.dsl.nodes.FlowStartNode;
import com.openjiuwen.studio.dsl.testsupport.LinearWorkflowTestSupport;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Smoke tests for {@link NodeBuildContext#root} + linear host assembly.
 *
 * @since 2026-08-17
 */

class NodeBuildContextRootTest {
    private static Map<String, Object> llmConf() {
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
        conf.put("deployMode", "cloud");
        conf.put("templateContent", List.of(Map.of("role", "user", "content", "{{query}}")));
        conf.put("responseFormat", Map.of("type", "text"));
        conf.put("enableHistory", false);
        conf.put(
                "userFields",
                Map.of("outputs", List.of(Map.of("id", "raw_output", "type", "string"))));
        return conf;
    }

    @Test
    void linearRun_closesVariableScope() {
        NodeBuildContext ctx = NodeBuildContext.root("host-wf-1");
        WorkflowVariableScope scope = ctx.variableScope();

        @SuppressWarnings("unchecked")
        Map<String, Object> out =
                LinearWorkflowTestSupport.executeLinear(
                        List.of(
                                FlowStartNode.fromConfigs("s", Map.of()),
                                FlowSetVariableNode.fromConfigs(
                                        "v",
                                        Map.of("variableMapping", Map.of("greeting", "hello")),
                                        scope,
                                        ctx.workflowId()),
                                FlowMessageNode.fromConfigs("m", Map.of("template", "done")),
                                FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))),
                        scope,
                        new LinearWorkflowTestSupport.ExecInputs(
                                Map.of("userFields", Map.of("seed", 1)),
                                mock(NodeSessionApi.class),
                                mock(ModelContext.class)));

        @SuppressWarnings("unchecked")
        Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
        assertThat(uf).containsEntry("greeting", "hello").containsEntry("seed", 1);
        assertThat(scope.isClosed()).isTrue();
        assertThatThrownBy(scope::snapshot).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void respectsMaxNestingFromProperties() {
        StudioDslNodeProperties props = new StudioDslNodeProperties();
        props.setMaxNestingDepth(1);
        NodeBuildContext root = NodeBuildContext.root("wf", props, null, null, null);
        assertThat(root.maxNestingDepth()).isEqualTo(1);
        assertThat(root.childDepth().nestingDepth()).isEqualTo(1);
    }

    @Test
    void llmAliasRunsInLinearWorkflow() {
        StudioEngineTestSupport.installLlm(
                new LlmChainEngine.ModelBridge() {
                    @Override
                    public AssistantMessage invoke(List<BaseMessage> messages) {
                        return new AssistantMessage("ok");
                    }

                    @Override
                    public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                        return List.<AssistantMessageChunk>of().iterator();
                    }
                });
        try {
            NodeBuildContext ctx =
                    StudioEngineTestSupport.withCurrentOverrides(NodeBuildContext.root("alias-wf"));
            WorkflowVariableScope scope = ctx.variableScope();
            Map<String, Object> out =
                    LinearWorkflowTestSupport.executeLinear(
                            List.of(
                                    FlowStartNode.fromConfigs("s", Map.of()),
                                    new FlowLlmNode(
                                            "llm",
                                            llmConf(),
                                            ctx.testOverrides() != null
                                                    ? ctx.testOverrides().llmBridge()
                                                    : null),
                                    FlowEndNode.fromConfigs("e", Map.of("responseTemplate", "{{answer}}"))),
                            scope,
                            new LinearWorkflowTestSupport.ExecInputs(
                                    Map.of("userFields", Map.of("query", "hi")),
                                    mock(NodeSessionApi.class),
                                    mock(ModelContext.class)));
            @SuppressWarnings("unchecked")
            Map<String, Object> uf = (Map<String, Object>) out.get("userFields");
            assertThat(uf).containsEntry("raw_output", "ok");
            assertThat(ctx.variableScope().isClosed()).isTrue();
        } finally {
            StudioEngineTestSupport.clear();
        }
    }
}
