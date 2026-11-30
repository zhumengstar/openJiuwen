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
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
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
 * SIT e10: branch {@code is_empty(${node_up.userFields.raw_output})} must see the LLM invoke bag,
 * not the empty IR placeholder, and take the default edge when the field is non-empty.
 *
 * @since 0.1.2
 */
class LlmUpstreamBranchRouteTest {
    private static final String CANARY = "UPSTREAM_CANARY";

    @BeforeEach
    void setUp() {
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(CANARY);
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
    void llmPlaceholderOutputsSchemaIsNull() throws Exception {
        Workflow workflow = load();
        assertThat(outputsSchema(workflow, "node_up"))
                .as("LLM empty-string outputs must not wipe raw_output")
                .isNull();
    }

    @Test
    void nonEmptyUpstreamRawOutputTakesDefaultBranch() throws Exception {
        WorkflowOutput out = invoke(load());
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("defMark")).isEqualTo(CANARY);
        assertThat(fields.get("ifMark")).isEqualTo("");
    }

    private static Workflow load() {
        return StudioIrSdk.loadWorkflow(
                ir(),
                IrAssembleContext.builder()
                        .workflowId("wf-e10-upstream")
                        .buildContext(StudioEngineTestSupport.context("wf-e10-upstream"))
                        .modelMapping(
                                IrModelMapping.filledPlaceholders(
                                        Set.of("gpt-test"), "http://127.0.0.1:9", "k"))
                        .build());
    }

    private static WorkflowOutput invoke(Workflow flow) {
        WorkflowSession session =
                new WorkflowSession("wf-e10", null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "q"), session, null);
    }

    private static Map<String, Object> ir() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-e10-upstream");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        llmNode("node_up", "UPSTREAM"),
                        branchNode(),
        llmNode("node_llm_if", "IF"),
                        llmNode("node_llm_default", "DEFAULT"),
                        endNode()));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_up", null),
                        edge("node_up", "node_branch", null),
                        edge("node_branch", "node_llm_if", "node_branch-if"),
                        edge("node_branch", "node_llm_default", "default"),
                        edge("node_llm_if", "node_end", null),
                        edge("node_llm_default", "node_end", null)));
        return ir;
    }

    private static Map<String, Object> startNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_start");
        n.put("type", "jiuwen.start");
        n.put("configs", Map.of());
        n.put("inputs", Map.of());
        n.put("outputs", Map.of("systemFields", Map.of("query", "")));
        return n;
    }

    private static Map<String, Object> llmNode(String id, String prompt) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://127.0.0.1:9")));
        configs.put("templateContent", List.of(Map.of("role", "user", "content", prompt)));
        configs.put("deployMode", "cloud");
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put("enableHistory", false);
        configs.put(
                "userFields",
                Map.of(
                        "inputs",
                        List.of(),
                        "outputs",
                        List.of(Map.of("id", "raw_output", "type", "string", "sourceType", "null"))));
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", "jiuwen.LLMComponent");
        n.put("configs", configs);
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    private static Map<String, Object> branchNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_branch");
        n.put("type", "jiuwen.branch");
        n.put(
                "configs",
                Map.of(
                        "branches",
                        List.of(
                                Map.of(
                                        "id",
                                        "node_branch-if",
                                        "boolExpression",
                                        "(is_empty(${node_up.userFields.raw_output}))"),
                                Map.of("id", "default"))));
        n.put("inputs", Map.of());
        n.put("outputs", Map.of());
        return n;
    }

    private static Map<String, Object> endNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{ifMark}}{{defMark}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "ifMark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_llm_if.userFields.raw_output}"),
                                        Map.of(
                                                "id",
                                                "defMark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                "${node_llm_default.userFields.raw_output}")),
                                "outputs",
                                List.of())));
        n.put(
                "inputs",
                Map.of(
                        "userFields",
                        Map.of(
                                "ifMark",
                                "${node_llm_if.userFields.raw_output}",
                                "defMark",
                                "${node_llm_default.userFields.raw_output}")));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> edge(String from, String to, String branchId) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("componentId", from);
        if (branchId != null) {
            source.put("branchId", branchId);
        }
        return Map.of("source", source, "target", Map.of("componentId", to));
    }

    private static Map<String, Object> userFields(Object result) {
        if (!(result instanceof Map<?, ?> resultMap)) {
            throw new AssertionError("expected result map");
        }
        Object fields = resultMap.get("userFields");
        if (!(fields instanceof Map<?, ?> fieldMap)) {
            throw new AssertionError("expected userFields map");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        fieldMap.forEach((key, value) -> out.put(String.valueOf(key), value));
        return out;
    }

    private static Object outputsSchema(Workflow workflow, String compId) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec nodeConfig = internal.getConfig().getSpec().getCompConfigs().get(compId);
        assertThat(nodeConfig).isNotNull();
        return nodeConfig.getIoConfigs().getOutputsSchema();
    }
}
