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
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Python {@code IRConverter._add_component}: a top-level LLM with {@code configs.stream=true}
 * (non-JSON response format) registers {@link ComponentAbility#STREAM}, exactly like a loop-body
 * LLM. JSON response format and {@code stream=false} keep the batch ability.
 *
 * @since 0.1.3
 */
class TopLevelLlmStreamAbilityAssembleTest {
    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    @Test
    void streamLlmRegistersStreamOnly() throws Exception {
        NodeSpec config = nodeConfig(assemble(streamLlm(false)), "node_llm");
        assertThat(config.getAbilities())
                .as("Python _add_component registers comp_ability=[STREAM] for stream LLM")
                .contains(ComponentAbility.STREAM)
                .doesNotContain(ComponentAbility.INVOKE);
    }

    @Test
    void batchLlmHasNoStreamAbility() throws Exception {
        NodeSpec config = nodeConfig(assemble(batchLlm()), "node_llm");
        assertThat(config.getAbilities())
                .as("batch LLM keeps Python's default ability completion (no explicit STREAM)")
                .doesNotContain(ComponentAbility.STREAM);
    }

    @Test
    void jsonResponseFormatHasNoStreamAbility() throws Exception {
        NodeSpec config = nodeConfig(assemble(streamLlm(true)), "node_llm");
        assertThat(config.getAbilities())
                .as("Python _add_component skips STREAM when responseFormat.type == json")
                .doesNotContain(ComponentAbility.STREAM);
    }

    @Test
    void streamLlmExecutesStreamPath() {
        AtomicInteger invokeCalls = new AtomicInteger();
        AtomicInteger streamCalls = new AtomicInteger();
        StudioEngineTestSupport.installLlm(new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                invokeCalls.incrementAndGet();
                return new AssistantMessage("batch");
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                streamCalls.incrementAndGet();
                AssistantMessageChunk body = new AssistantMessageChunk();
                body.setContent("streamed");
                AssistantMessageChunk terminal = new AssistantMessageChunk();
                terminal.setContent("");
                terminal.setFinishReason("stop");
                return List.of(body, terminal).iterator();
            }
        });
        Workflow workflow = assemble(streamLlm(false));

        WorkflowOutput out = workflow.invoke(
                Map.of("query", "hi"),
                new WorkflowSession(
                        "repro-top-level-stream-exec", null, null, InMemoryState.create(), null),
                null);

        assertThat(out).isNotNull();
        assertThat(streamCalls.get()).as("top-level LLM must take the STREAM ability").isEqualTo(1);
        assertThat(invokeCalls.get()).as("top-level LLM must not be batch-invoked").isZero();
    }

    private static Workflow assemble(Map<String, Object> llmNode) {
        Map<String, Object> ir = ir(llmNode);
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("repro-top-level-stream-ability")
                        .modelMapping(IrModelMapping.filledPlaceholders(
                                IrModelMapping.collectModelNames(ir), "https://test.local", "k"))
                        .buildContext(StudioEngineTestSupport.context("repro-top-level-stream-ability"))
                        .build());
    }

    /**
     * Read a root component's node config from the assembled workflow.
     *
     * @param workflow assembled workflow
     * @param id component id
     * @return node spec
     * @throws Exception reflection failure
     */
    private static NodeSpec nodeConfig(Workflow workflow, String id) throws Exception {
        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        NodeSpec config = internal.getConfig().getSpec().getCompConfigs().get(id);
        assertThat(config).as("%s node config", id).isNotNull();
        return config;
    }

    /**
     * Minimal start → LLM → end IR.
     *
     * @param llmNode LLM component
     * @return IR map
     */
    private static Map<String, Object> ir(Map<String, Object> llmNode) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-top-level-stream-ability");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        llmNode,
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_llm"), edge("node_llm", "node_end")));
        return ir;
    }

    /**
     * Streaming LLM node.
     *
     * @param jsonResponse whether to declare a JSON response format
     * @return component map
     */
    private static Map<String, Object> streamLlm(boolean jsonResponse) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("stream", true);
        configs.put("enableHistory", false);
        configs.put("templateContent", List.of(Map.of("role", "user", "content", "hi")));
        configs.put("deployMode", "cloud");
        configs.put(
                "model",
                Map.of(
                        "modelName",
                        "m1",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "https://test.local")));
        configs.put(
                "userFields",
                Map.of("outputs", List.of(Map.of("id", "raw_output", "type", "string"))));
        configs.put("responseFormat", Map.of("type", jsonResponse ? "json" : "text"));
        if (jsonResponse) {
            configs.put(
                    "userFields",
                    Map.of("outputs", List.of(Map.of("id", "result", "type", "object"))));
        }
        return node("node_llm", "jiuwen.LLMComponent", configs);
    }

    /**
     * Batch LLM node (stream=false).
     *
     * @return component map
     */
    private static Map<String, Object> batchLlm() {
        return node(
                "node_llm",
                "jiuwen.LLMComponent",
                Map.of("stream", false, "model", Map.of("modelName", "m1", "modelType", "OpenAI")));
    }

    private static Map<String, Object> node(String id, String type, Map<String, Object> configs) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", id);
        node.put("type", type);
        node.put("configs", configs);
        return node;
    }

    private static Map<String, Object> edge(String src, String tgt) {
        return Map.of(
                "source", Map.of("componentId", src), "target", Map.of("componentId", tgt));
    }
}
