/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowCard;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.Start;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowEndNode;
import com.openjiuwen.studio.dsl.nodes.FlowLlmNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Problem 2 / 断言 F1 (§3): with Python-aligned wiring, LLM {@code userFields.answer}
 * must reach end. Host refs like {@code {{llm.answer}}} are §4/SUT, not this module.
 *
 * @since 2026-09-03
 */
class FlowLlmToEndDataPassGraphTest {
    private static final String LLM_TEXT = "报销需先提交申请单并经部门审批";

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
    void endAnswer_receivesLlmUserFieldsAnswer_pythonAlignedWiring() {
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

        Workflow flow = new Workflow(new WorkflowCard("wf-llm-end", "f1"));
        flow.setStartComp("start", new Start(), Map.of("query", "${query}"), null);
        flow.addWorkflowComp(
                "llm",
                llm,
                Map.of("userFields", Map.of("query", "${start.query}")),
                null);
        // Python-aligned: map ${llm.userFields.answer} into end input, template {{answer}}
        flow.setEndComp("end", end, Map.of("answer", "${llm.userFields.answer}"), null);
        flow.addConnection("start", "llm");
        flow.addConnection("llm", "end");

        WorkflowSession session =
                new WorkflowSession("wf-llm-end", null, null, InMemoryState.create(), null);
        WorkflowOutput out = flow.invoke(Map.of("query", "什么是报销流程？"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(endAnswer(out)).isEqualTo(LLM_TEXT);
    }

    @SuppressWarnings("unchecked")
    private static String endAnswer(WorkflowOutput out) {
        Object result = out.getResult();
        assertThat(result).isInstanceOf(Map.class);
        Map<String, Object> m = (Map<String, Object>) result;
        Object answer = m.get("answer");
        if (answer == null || String.valueOf(answer).isBlank()) {
            Object uf = m.get("userFields");
            if (uf instanceof Map<?, ?> um) {
                answer = um.get("answer");
            }
        }
        return answer == null ? "" : String.valueOf(answer);
    }
}
