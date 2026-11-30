/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.graph.PregelGraph;
import com.openjiuwen.core.graph.Vertex;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.NodeSpec;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.component.ComponentAbility;
import com.openjiuwen.core.workflow.component.loop.LoopGroup;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.nodes.FlowLoopNode;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Python {@code IRConverter._add_component}: a loop-body LLM with {@code configs.stream=true}
 * (non-JSON response format) registers {@link ComponentAbility#STREAM} on the {@code LoopGroup},
 * so the body LLM streams exactly like Python.
 *
 * @since 0.1.3
 */
class LoopBodyStreamAbilityAssembleTest {
    @Test
    void streamLlmLoopBodyRegistersStreamOnly() throws Exception {
        NodeSpec config = loopBodyConfig(streamLlm(false));
        assertThat(config.getAbilities())
                .as("Python _add_component registers comp_ability=[STREAM] for stream LLM")
                .contains(ComponentAbility.STREAM)
                .doesNotContain(ComponentAbility.INVOKE);
    }

    @Test
    void batchLlmLoopBodyHasNoStreamAbility() throws Exception {
        NodeSpec config = loopBodyConfig(batchLlm());
        assertThat(config.getAbilities())
                .as("batch body keeps Python's default ability completion (no explicit STREAM)")
                .doesNotContain(ComponentAbility.STREAM);
    }

    @Test
    void jsonResponseFormatLoopBodyHasNoStreamAbility() throws Exception {
        NodeSpec config = loopBodyConfig(streamLlm(true));
        assertThat(config.getAbilities())
                .as("Python _add_component skips STREAM when responseFormat.type == json")
                .doesNotContain(ComponentAbility.STREAM);
    }

    @Test
    void streamLlmLoopBodyExecutesStreamPath() {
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
        try {
            Workflow workflow = StudioIrSdk.loadWorkflow(
                    loopIr(streamLlm(false)),
                    IrAssembleContext.builder()
                            .workflowId("repro-loop-stream-exec")
                            .modelMapping(IrModelMapping.filledPlaceholders(
                                    IrModelMapping.collectModelNames(loopIr(streamLlm(false))),
                                    "https://test.local",
                                    "k"))
                            .buildContext(StudioEngineTestSupport.context("repro-loop-stream-exec"))
                            .build());
            WorkflowOutput out = workflow.invoke(
                    Map.of("query", "hi"),
                    new WorkflowSession(
                            "repro-loop-stream-exec", null, null, InMemoryState.create(), null),
                    null);
            assertThat(out).isNotNull();
            assertThat(streamCalls.get()).as("loop-body LLM must take the STREAM ability").isEqualTo(1);
            assertThat(invokeCalls.get()).as("loop-body LLM must not be batch-invoked").isZero();
        } finally {
            StudioEngineTestSupport.clear();
        }
    }

    /**
     * Read the loop body node config from the assembled {@code LoopGroup}.
     *
     * @param bodyNode loop body LLM node
     * @return body node config
     * @throws Exception reflection failure
     */
    private static NodeSpec loopBodyConfig(Map<String, Object> bodyNode) throws Exception {
        Map<String, Object> ir = loopIr(bodyNode);
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        Workflow workflow = StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId("repro-loop-stream-ability")
                        .modelMapping(mapping)
                        .build());

        Field internalField = Workflow.class.getDeclaredField("internal");
        internalField.setAccessible(true);
        Object raw = internalField.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow");
        }
        Object graph = internal.getGraph();
        if (!(graph instanceof PregelGraph pregelGraph)) {
            return fail("expected PregelGraph but was %s", graph);
        }
        Vertex vertex = pregelGraph.getVertex("node_loop");
        assertThat(vertex).as("loop vertex").isNotNull();
        Object executable = vertex.getExecutable();
        if (!(executable instanceof FlowLoopNode loopNode)) {
            throw new AssertionError("expected FlowLoopNode");
        }
        Object loopGroup = loopNode.assembledLoop().component().getLoopGroup();
        if (!(loopGroup instanceof LoopGroup group)) {
            return fail("expected LoopGroup but was %s", loopGroup);
        }
        return group.getConfig().getSpec().getCompConfigs().get("node_llm");
    }

    /**
     * Minimal start → loop(body LLM) → end IR.
     *
     * @param bodyNode loop body LLM node
     * @return IR map
     */
    private static Map<String, Object> loopIr(Map<String, Object> bodyNode) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "repro-loop-stream-ability");
        ir.put(
                "components",
                List.of(
                        node("node_start", "jiuwen.start", Map.of()),
                        loopNode(),
                        bodyNode,
                        node("node_end", "jiuwen.end", Map.of("responseTemplate", "{{answer}}"))));
        ir.put(
                "connections",
                List.of(edge("node_start", "node_loop"), edge("node_loop", "node_end")));
        return ir;
    }

    /**
     * Loop node with one body id and one iteration.
     *
     * @return component map
     */
    private static Map<String, Object> loopNode() {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("loopType", "numLoop");
        configs.put("loopBody", List.of("node_llm"));
        Map<String, Object> node = node("node_loop", "jiuwen.loop", configs);
        node.put("inputs", Map.of("numLoopVar", 1));
        return node;
    }

    /**
     * Streaming LLM body node.
     *
     * @param jsonResponse whether to declare a JSON response format
     * @return component map
     */
    private static Map<String, Object> streamLlm(boolean jsonResponse) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("stream", true);
        configs.put("enableHistory", false);
        configs.put(
                "templateContent", List.of(Map.of("role", "user", "content", "hi")));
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
            configs.put("userFields", Map.of("outputs", List.of(Map.of("id", "result", "type", "object"))));
        }
        return node("node_llm", "jiuwen.LLMComponent", configs);
    }

    /**
     * Batch LLM body node (stream=false).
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
