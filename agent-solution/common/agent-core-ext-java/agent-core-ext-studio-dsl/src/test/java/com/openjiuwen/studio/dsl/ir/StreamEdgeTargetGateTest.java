/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.openjiuwen.core.foundation.llm.schema.AssistantMessage;
import com.openjiuwen.core.foundation.llm.schema.AssistantMessageChunk;
import com.openjiuwen.core.foundation.llm.schema.BaseMessage;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.studio.dsl.contract.EmptyToolRegistry;
import com.openjiuwen.studio.dsl.exec.StudioEngineTestOverrides;
import com.openjiuwen.studio.dsl.flowagent.FlowAgentEngine;
import com.openjiuwen.studio.dsl.llmchain.LlmChainEngine;
import com.openjiuwen.studio.dsl.testsupport.StudioEngineTestSupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * #406 M8 / Task 18 — stream-edge target gate parity with the Python oracle
 * {@code IRConverter._is_stream_connection} ({@code ir_converter.py:2972-3006}): an edge may be
 * wired as a stream edge only when the TARGET is stream-input-capable
 * ({@code _STREAM_INPUT_CAPABLE_TARGET_TYPES}: end/flowAgent/message/card/streamTransform plus
 * the aggregate family), and aggregate targets are ALWAYS batch — a stream edge would trigger
 * COLLECT and skip the io_state read path aggregate relies on. Before this gate Java only
 * looked at the source, so {@code LLM(stream) -> jiuwen.code} and
 * {@code LLM(stream) -> aggregate} were wired as stream edges.
 *
 * <p>Also pins the M26 carry items: the schema-ref edge completion must apply the same target
 * gate (oracle {@code ir_converter.py:2040-2043}), and the stream-source family follows oracle
 * {@code ir_stream_source_ids} ({@code ir_converter.py:1664-1680}): exact LLM family plus
 * streaming API types {@code plugin/api/flowApi/agent/flowAgent} — agent/flowAgent with
 * {@code streaming=true} are stream sources (previously missed), while streamTransform and
 * LLMReAct never are (previously over-included).
 *
 * @since 2026-09-29
 */
class StreamEdgeTargetGateTest {
    private static final String STREAM_CANARY = "M8-STREAM-CANARY";
    private static final String PROMPT = "M8-PROMPT";

    private static boolean pythonAvailable;

    @BeforeAll
    static void checkPython() throws Exception {
        try {
            Process process = new ProcessBuilder("python3", "-c", "print(1)").start();
            try (java.io.InputStream out = process.getInputStream();
                    java.io.InputStream err = process.getErrorStream()) {
                out.transferTo(java.io.OutputStream.nullOutputStream());
                err.transferTo(java.io.OutputStream.nullOutputStream());
                pythonAvailable = process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
            }
        } catch (IOException ex) {
            pythonAvailable = false;
        }
    }

    @BeforeEach
    void setUp() {
        // Same canary for invoke and stream: the batch path is asserted by VALUE, so the
        // assertion must not depend on which ability the engine picks for the LLM.
        LlmChainEngine.ModelBridge llm = new LlmChainEngine.ModelBridge() {
            @Override
            public AssistantMessage invoke(List<BaseMessage> messages) {
                return new AssistantMessage(STREAM_CANARY);
            }

            @Override
            public Iterator<AssistantMessageChunk> stream(List<BaseMessage> messages) {
                AssistantMessageChunk body = new AssistantMessageChunk();
                body.setContent(STREAM_CANARY);
                AssistantMessageChunk terminal = new AssistantMessageChunk();
                terminal.setContent("");
                terminal.setFinishReason("stop");
                return List.of(body, terminal).iterator();
            }
        };
        FlowAgentEngine.ReactBridge agent = new FlowAgentEngine.ReactBridge() {
            @Override
            public Map<String, Object> invoke(Map<String, Object> mappedInputs) {
                return Map.of("output", STREAM_CANARY, "result_type", "answer");
            }

            @Override
            public Iterator<Object> stream(Map<String, Object> mappedInputs) {
                return List.of().iterator();
            }
        };
        StudioEngineTestSupport.install(
                StudioEngineTestOverrides.builder().llmBridge(llm).flowAgentBridge(agent).build());
    }

    @AfterEach
    void tearDown() {
        StudioEngineTestSupport.clear();
    }

    /**
     * Scenario 1 (oracle: {@code jiuwen.code} ∉ {@code _STREAM_INPUT_CAPABLE_TARGET_TYPES}):
     * {@code LLM(stream) -> code} must be a BATCH edge, and the code node must receive the
     * LLM's final value (not stream frames) — echoed through the code output into end.
     */
    @Test
    void llmStreamIntoCode_wiresBatchEdge_codeReceivesFinalValue() {
        Workflow workflow = load(codeIr());
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(batch.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> jiuwen.code must be a batch edge")
                .contains("node_code");
        assertThat(stream.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> jiuwen.code must NOT be a stream edge")
                .doesNotContain("node_code");

        assumeTrue(pythonAvailable, "python3 not available");
        WorkflowOutput out = invoke(workflow, "wf-m8-code");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("mark"))
                .as("code must receive the streaming LLM's final value through the batch edge")
                .isEqualTo("CODE:" + STREAM_CANARY);
    }

    /**
     * Scenario 2 (oracle: {@code jiuwen.message} ∈ capable set): {@code LLM(stream) ->
     * message} stays a stream edge — the target gate must not over-narrow.
     */
    @Test
    void llmStreamIntoMessage_wiresStreamEdge() {
        Workflow workflow = load(messageIr(llmStreamNode()));
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(stream.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> jiuwen.message must stay a stream edge")
                .contains("node_msg");
        assertThat(batch.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> jiuwen.message must not be duplicated as a batch edge")
                .doesNotContain("node_msg");
    }

    /**
     * Scenario 3 (oracle: aggregate ∈ {@code _AGGREGATE_TYPES} → always False): {@code
     * LLM(stream) -> aggregate} must be a BATCH edge — aggregate resolves {@code $ref} fields
     * from io_state after the stream LLM's final output is committed; a stream edge would
     * trigger COLLECT and skip that path.
     */
    @Test
    void llmStreamIntoAggregate_wiresBatchEdge_resolvesFinalValue() {
        Workflow workflow = load(aggregateIr());
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(batch.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> aggregate must be a batch edge")
                .contains("node_agg");
        assertThat(stream.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> aggregate must NOT be a stream edge (COLLECT would skip"
                        + " the io_state read path)")
                .doesNotContain("node_agg");

        WorkflowOutput out = invoke(workflow, "wf-m8-agg");
        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        Map<String, Object> fields = userFields(out.getResult());
        assertThat(fields.get("mark"))
                .as("aggregate must resolve the streaming LLM's final value from io_state")
                .isEqualTo(STREAM_CANARY);
    }

    /**
     * M26 carry: the schema-ref edge completion must apply the same target gate (oracle
     * {@code ir_converter.py:2040-2043}). A mix-mode {@code jiuwen.code} target — its schema
     * references both a streaming LLM and a non-stream node, but only one edge is declared —
     * must get NO completion at all: code is not stream-input-capable, so neither the stream
     * branch nor the mix-mode batch branch (oracle {@code ir_converter.py:2047-2053}) may
     * fire for it.
     */
    @Test
    void mixModeCodeTarget_getsNoSchemaRefCompletion() {
        Workflow workflow = load(mixModeCodeIr());
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(stream.getOrDefault("node_s", List.of()))
                .as("non-capable code target must not get a completed stream edge")
                .doesNotContain("node_code");
        assertThat(batch.getOrDefault("node_a", List.of()))
                .as("non-capable code target must not get a completed batch edge either")
                .doesNotContain("node_code");
        assertThat(batch.getOrDefault("node_s", List.of()))
                .as("stream source into non-capable code target must not fall back to batch")
                .doesNotContain("node_code");
        assertThat(batch.getOrDefault("node_code", List.of()))
                .as("only the declared code -> end edge may exist")
                .containsExactly("node_end");
    }

    /**
     * M26 carry (under-count fix): oracle {@code _STREAMING_API_TYPES} includes {@code
     * jiuwen.agent}/{@code jiuwen.flowAgent} with {@code streaming=true} — a streaming
     * flowAgent into a capable target must be a stream edge. Java previously did not treat
     * flowAgent as a stream source at all (missed stream wiring).
     */
    @Test
    void flowAgentStreamingIntoMessage_wiresStreamEdge() {
        Workflow workflow = load(messageIr(producerNode("node_agent", "jiuwen.flowAgent")));
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(stream.getOrDefault("node_agent", List.of()))
                .as("flowAgent(streaming) -> message must be a stream edge (oracle"
                        + " _STREAMING_API_TYPES)")
                .contains("node_msg");
        assertThat(batch.getOrDefault("node_agent", List.of()))
                .as("flowAgent(streaming) -> message must not be a batch edge")
                .doesNotContain("node_msg");
    }

    /**
     * Positive control: streamTransform IS in the capable target set — {@code LLM(stream) ->
     * streamTransform} keeps its stream edge. The source gate excludes streamTransform as a
     * producer, not as a consumer.
     */
    @Test
    void llmStreamIntoStreamTransform_wiresStreamEdge() {
        Workflow workflow = load(streamTransformIr());
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(stream.getOrDefault("node_llm", List.of()))
                .as("LLM(stream) -> streamTransform must stay a stream edge (capable target)")
                .contains("node_st");
    }

    /**
     * Oracle {@code ir_stream_source_ids} never contains {@code jiuwen.streamTransform} — it
     * is only a stream-input-capable TARGET. A streamTransform producer edge is batch (its
     * consumers resolve the final transformed value from io_state), even if the node carries
     * a stray stream flag.
     */
    @Test
    void streamTransformSourceIntoMessage_wiresBatchEdge() {
        Workflow workflow = load(streamTransformSourceIr());
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(batch.getOrDefault("node_st", List.of()))
                .as("streamTransform -> message must be a batch edge (never a stream source)")
                .contains("node_msg");
        assertThat(stream.getOrDefault("node_st", List.of()))
                .as("streamTransform must not be wired as a stream source")
                .doesNotContain("node_msg");
    }

    /**
     * Oracle {@code ir_stream_source_ids} matches the raw type string: {@code jiuwen.LLMReAct}
     * is in neither the exact LLM family nor {@code _STREAMING_API_TYPES} (the oracle converts
     * it to a FlowAgent component but keeps the raw type for stream-source membership), so an
     * LLMReAct producer edge is batch even with {@code streaming=true}.
     */
    @Test
    void llmReactStreamingIntoMessage_wiresBatchEdge() {
        Workflow workflow = load(messageIr(producerNode("node_react", "jiuwen.LLMReAct")));
        Map<String, List<String>> batch = edges(workflow);
        Map<String, List<String>> stream = streamEdges(workflow);

        assertThat(batch.getOrDefault("node_react", List.of()))
                .as("LLMReAct(streaming) -> message must be a batch edge (raw type is not an"
                        + " oracle stream source)")
                .contains("node_msg");
        assertThat(stream.getOrDefault("node_react", List.of()))
                .as("LLMReAct must not be wired as a stream source")
                .doesNotContain("node_msg");
    }

    private static Workflow load(Map<String, Object> ir) {
        return StudioIrSdk.loadWorkflow(
                ir,
                IrAssembleContext.builder()
                        .workflowId(String.valueOf(ir.get("workflowId")))
                        .toolRegistry(EmptyToolRegistry.INSTANCE)
                        .buildContext(StudioEngineTestSupport.context("wf-m8"))
                        .modelMapping(
                                IrModelMapping.filledPlaceholders(
                                        Set.of("gpt-test"), "http://127.0.0.1:9", "k"))
                        .build());
    }

    private static WorkflowOutput invoke(Workflow flow, String ns) {
        WorkflowSession session = new WorkflowSession(ns, null, null, InMemoryState.create(), null);
        return flow.invoke(Map.of("query", "m8-query"), session, null);
    }

    /**
     * start → LLM(stream) → code → end: code echoes the LLM value so the batch read path is
     * value-assertable.
     *
     * @return IR map
     */
    private static Map<String, Object> codeIr() {
        Map<String, Object> ir = baseIr("wf-m8-code");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        llmStreamNode(),
                        codeNode(),
                        endNode("${node_code.userFields.raw_output}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_llm"),
                        conn("node_llm", "node_code"),
                        conn("node_code", "node_end")));
        return ir;
    }

    /**
     * start → producer → message → end; the producer component varies per scenario. End reads
     * the message output so no extra schema-ref completion fires into it.
     *
     * @param producer producer component map
     * @return IR map
     */
    private static Map<String, Object> messageIr(Map<String, Object> producer) {
        String sourceId = String.valueOf(producer.get("id"));
        Map<String, Object> ir = baseIr("wf-m8-msg");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        producer,
                        messageNode("${" + sourceId + ".userFields.raw_output}"),
                        endNode("${node_msg.userFields.text}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", sourceId),
                        conn(sourceId, "node_msg"),
                        conn("node_msg", "node_end")));
        return ir;
    }

    /**
     * start → LLM(stream) → aggregate → end: aggregate reads the LLM value via io_state.
     *
     * @return IR map
     */
    private static Map<String, Object> aggregateIr() {
        Map<String, Object> ir = baseIr("wf-m8-agg");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        llmStreamNode(),
                        aggregateNode(),
                        endNode("${node_agg.userFields.group1}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_llm"),
                        conn("node_llm", "node_agg"),
                        conn("node_agg", "node_end")));
        return ir;
    }

    /**
     * start → LLM(stream) → streamTransform → end (capable-target positive control).
     *
     * @return IR map
     */
    private static Map<String, Object> streamTransformIr() {
        Map<String, Object> ir = baseIr("wf-m8-st");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        llmStreamNode(),
                        streamTransformNode("node_st", false),
                        endNode("${node_st.userFields.raw_output}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_llm"),
                        conn("node_llm", "node_st"),
                        conn("node_st", "node_end")));
        return ir;
    }

    /**
     * start → streamTransform(stream flag) → message → end (source-side exclusion pin).
     *
     * @return IR map
     */
    private static Map<String, Object> streamTransformSourceIr() {
        Map<String, Object> ir = baseIr("wf-m8-st-src");
        ir.put(
                "components",
                List.of(
                        startNode(),
                        streamTransformNode("node_st", true),
                        messageNode("${node_st.userFields.raw_output}"),
                        endNode("${node_msg.userFields.text}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_st"),
                        conn("node_st", "node_msg"),
                        conn("node_msg", "node_end")));
        return ir;
    }

    /**
     * Mix-mode code target: code is the declared target of {@code node_start -> node_code}
     * (so the completion scan reaches it), and its schema references a streaming LLM (node_s)
     * and a non-stream LLM (node_a) — neither wired into it.
     *
     * @return IR map
     */
    private static Map<String, Object> mixModeCodeIr() {
        Map<String, Object> ir = baseIr("wf-m8-mix-code");
        ir.put(
                "components",
                List.of(startNode(), llmNode("node_a", false), llmNode("node_s", true),
                        mixModeCodeNode(), endNode("${node_code.userFields.raw_output}")));
        ir.put(
                "connections",
                List.of(
                        conn("node_start", "node_a"),
                        conn("node_start", "node_s"),
                        conn("node_start", "node_code"),
                        conn("node_code", "node_end")));
        return ir;
    }

    private static Map<String, Object> baseIr(String workflowId) {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", workflowId);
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

    private static Map<String, Object> llmStreamNode() {
        return llmNode("node_llm", true);
    }

    /**
     * LLM node with an explicit stream switch.
     *
     * @param id component id
     * @param stream configs.stream value
     * @return component map
     */
    private static Map<String, Object> llmNode(String id, boolean stream) {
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
        configs.put("templateContent", List.of(Map.of("role", "user", "content", PROMPT)));
        configs.put("deployMode", "cloud");
        configs.put("responseFormat", Map.of("type", "text"));
        configs.put("enableHistory", false);
        configs.put("stream", stream);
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

    /**
     * Streaming-API-family producer (flowAgent / LLMReAct): {@code streaming=true} with a
     * studio model block; the raw output alias matches FlowAgentNode's invoke bag.
     *
     * @param id component id
     * @param type IR type
     * @return component map
     */
    private static Map<String, Object> producerNode(String id, String type) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put("strategy_name", "ReAct");
        configs.put("max_iteration", 1);
        configs.put("system_prompt", "You are M8Agent");
        configs.put("streaming", true);
        configs.put(
                "model",
                Map.of(
                        "modelName",
                        "gpt-test",
                        "modelType",
                        "OpenAI",
                        "extension",
                        Map.of("api_key", "k", "api_base", "http://127.0.0.1:9")));
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", type);
        n.put("configs", configs);
        n.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    /**
     * Code node echoing the LLM ref: proves the batch edge delivers the final value.
     *
     * @return component map
     */
    private static Map<String, Object> codeNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_code");
        n.put("type", "jiuwen.code");
        n.put(
                "configs",
                Map.of(
                        "language",
                        "python",
                        "exec_env",
                        "local",
                        "code",
                        "def main(args):\n    return {'raw_output': 'CODE:' + str(args.get('mark'))}\n"));
        n.put("inputs", Map.of("userFields", Map.of("mark", "${node_llm.userFields.raw_output}")));
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    /**
     * Mix-mode code node referencing a stream source and a non-stream source.
     *
     * @return component map
     */
    private static Map<String, Object> mixModeCodeNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_code");
        n.put("type", "jiuwen.code");
        n.put(
                "configs",
                Map.of(
                        "language",
                        "python",
                        "exec_env",
                        "local",
                        "code",
                        "def main(args):\n    return {'raw_output': 'CODE'}\n"));
        n.put(
                "inputs",
                Map.of(
                        "userFields",
                        Map.of(
                                "a", "${node_a.userFields.raw_output}",
                                "s", "${node_s.userFields.raw_output}")));
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    /**
     * Message node (stream-input-capable target).
     *
     * @param ref upstream reference for its input
     * @return component map
     */
    private static Map<String, Object> messageNode(String ref) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_msg");
        n.put("type", "jiuwen.message");
        n.put("configs", Map.of("template", "M8-MSG"));
        n.put("inputs", Map.of("userFields", Map.of("mark", ref)));
        n.put("outputs", Map.of("userFields", Map.of("text", "")));
        return n;
    }

    /**
     * Aggregate node (first-non-null over one group) reading the stream LLM via io_state.
     *
     * @return component map
     */
    private static Map<String, Object> aggregateNode() {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_agg");
        n.put("type", "jiuwen.aggregation");
        n.put(
                "configs",
                Map.of("mode", "first-non-null", "groups", Map.of("group1", List.of("mark"))));
        n.put("inputs", Map.of("userFields", Map.of("mark", "${node_llm.userFields.raw_output}")));
        n.put("outputs", Map.of("userFields", Map.of("group1", "")));
        return n;
    }

    /**
     * StreamTransform node; the stray stream flag pins the source-side exclusion.
     *
     * @param id component id
     * @param strayStreamFlag whether to add an (oracle-ignored) stream flag
     * @return component map
     */
    private static Map<String, Object> streamTransformNode(String id, boolean strayStreamFlag) {
        Map<String, Object> configs = new LinkedHashMap<>();
        configs.put(
                "transformer",
                Map.of(
                        "frame_template",
                        Map.of("result", "{{value}}"),
                        "variables",
                        List.of(Map.of("name", "value", "src_path", "a"))));
        if (strayStreamFlag) {
            configs.put("stream", true);
        }
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", id);
        n.put("type", "jiuwen.streamTransform");
        n.put("configs", configs);
        n.put("inputs", Map.of());
        n.put("outputs", Map.of("userFields", Map.of("raw_output", "")));
        return n;
    }

    /**
     * Batch end node (isStreamOut=false) carrying one ref through the template.
     *
     * @param ref reference expression for the mark field
     * @return component map
     */
    private static Map<String, Object> endNode(String ref) {
        Map<String, Object> n = new LinkedHashMap<>();
        n.put("id", "node_end");
        n.put("type", "jiuwen.end");
        n.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{mark}}",
                        "isStreamOut",
                        false,
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of(
                                                "id",
                                                "mark",
                                                "sourceType",
                                                "ref",
                                                "value",
                                                ref)),
                                "outputs",
                                List.of())));
        n.put("inputs", Map.of("userFields", Map.of("mark", ref)));
        n.put("outputs", Map.of("responseContent", ""));
        return n;
    }

    private static Map<String, Object> conn(String from, String to) {
        return Map.of("source", Map.of("componentId", from), "target", Map.of("componentId", to));
    }

    private static Map<String, List<String>> edges(Workflow workflow) {
        if (!(workflow.getInternalDrawable() instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow internal drawable");
        }
        return internal.getConfig().getSpec().getEdges();
    }

    private static Map<String, List<String>> streamEdges(Workflow workflow) {
        if (!(workflow.getInternalDrawable() instanceof BaseWorkflow internal)) {
            throw new AssertionError("expected BaseWorkflow internal drawable");
        }
        return internal.getConfig().getSpec().getStreamEdges();
    }

    private static Map<String, Object> userFields(Object result) {
        if (!(result instanceof Map<?, ?> resultMap)) {
            throw new AssertionError("expected result map, got: " + result);
        }
        Object fields = resultMap.get("userFields");
        if (!(fields instanceof Map<?, ?> fieldMap)) {
            throw new AssertionError("expected userFields map, got: " + result);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        fieldMap.forEach((key, value) -> out.put(String.valueOf(key), value));
        return out;
    }
}
