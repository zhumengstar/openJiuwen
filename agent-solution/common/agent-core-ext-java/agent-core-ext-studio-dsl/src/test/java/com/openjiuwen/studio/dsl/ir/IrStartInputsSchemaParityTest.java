/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.openjiuwen.core.session.internal.WorkflowSession;
import com.openjiuwen.core.session.state.InMemoryState;
import com.openjiuwen.core.workflow.BaseWorkflow;
import com.openjiuwen.core.workflow.Workflow;
import com.openjiuwen.core.workflow.WorkflowExecutionState;
import com.openjiuwen.core.workflow.WorkflowOutput;
import com.openjiuwen.core.workflow.NodeSpec;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Regression for start {@code inputs_schema} / {@code outputs_schema=null} (Python
 * {@code IRConverter._build_start_inputs_schema} + {@code set_start_comp} parity).
 *
 * @since 0.1.1
 */
class IrStartInputsSchemaParityTest {
    /**
     * Defaults only when start node map is null.
     *
     * @throws Exception reflection failure
     */
    @Test
    void buildStartInputsSchema_defaultsOnlyWhenNodeNull() throws Exception {
        Map<String, Object> schema = invokeBuildStartInputsSchema(null);
        assertThat(schema)
                .containsExactly(
                        Map.entry("query", "${query}"),
                        Map.entry("sys", "${sys}"),
                        Map.entry("global_variables", "${global_variables}"));
    }

    /**
     * Defaults when configs missing or wrong type.
     *
     * @throws Exception reflection failure
     */
    @Test
    void buildStartInputsSchema_defaultsWhenConfigsMissingOrWrongType() throws Exception {
        assertDefaultsOnly(Map.of("id", "node_start", "type", "jiuwen.start"));
        assertDefaultsOnly(
                Map.of(
                        "id",
                        "node_start",
                        "type",
                        "jiuwen.start",
                        "configs",
                        "not-a-map"));
    }

    /**
     * Defaults when userFields / inputs missing or wrong type.
     *
     * @throws Exception reflection failure
     */
    @Test
    void startSchema_defaultsWhenUserFieldsBad() throws Exception {
        assertDefaultsOnly(
                Map.of(
                        "id",
                        "node_start",
                        "configs",
                        Map.of("systemFields", Map.of())));
        assertDefaultsOnly(
                Map.of(
                        "id",
                        "node_start",
                        "configs",
                        Map.of("userFields", "not-a-map")));
        assertDefaultsOnly(
                Map.of(
                        "id",
                        "node_start",
                        "configs",
                        Map.of("userFields", Map.of("outputs", List.of()))));
        assertDefaultsOnly(
                Map.of(
                        "id",
                        "node_start",
                        "configs",
                        Map.of("userFields", Map.of("inputs", "not-a-list"))));
    }

    /**
     * Appends user field ids and skips reserved / empty / illegal entries.
     *
     * @throws Exception reflection failure
     */
    @Test
    void startSchema_appendsFieldsSkipsReserved() throws Exception {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_start");
        node.put(
                "configs",
                Map.of(
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(
                                        Map.of("id", "account", "type", "string"),
                                        Map.of("id", "query", "type", "string"),
                                        Map.of("id", "sys", "type", "string"),
                                        Map.of("id", "global_variables", "type", "string"),
                                        Map.of("id", "  ", "type", "string"),
                                        Map.of("type", "string"),
                                        "not-a-map",
                                        Map.of("id", "currency", "type", "string")))));

        Map<String, Object> schema = invokeBuildStartInputsSchema(node);
        assertThat(schema)
                .containsEntry("query", "${query}")
                .containsEntry("sys", "${sys}")
                .containsEntry("global_variables", "${global_variables}")
                .containsEntry("account", "${account}")
                .containsEntry("currency", "${currency}")
                .doesNotContainKey(" ")
                .hasSize(5);
    }

    /**
     * ISSUE #234 / RT-031-04-13 execution guard: top-level {@code query} survives
     * {@code loadWorkflowJson} → {@code invoke} into message/end output (not schema-only).
     *
     * @throws Exception assemble / invoke failure
     */
    @Test
    void loadWorkflowJson_invoke_topLevelQueryReachesEndResult() throws Exception {
        String json = new ObjectMapper().writeValueAsString(minimalStartMessageEndIr());
        Workflow workflow = StudioIrSdk.loadWorkflowJson(json);

        WorkflowSession session =
                new WorkflowSession("wf-start-query-exec", null, null, InMemoryState.create(), null);
        WorkflowOutput out = workflow.invoke(Map.of("query", "hello"), session, null);

        assertThat(out.getState()).isEqualTo(WorkflowExecutionState.COMPLETED);
        assertThat(endPayloadText(out))
                .as("start top-level query must reach message→end (ISSUE #234)")
                .contains("hello");
    }

    /**
     * Assembled start keeps Python-aligned inputs and null outputsSchema.
     *
     * @throws Exception assemble or reflection failure
     */
    @Test
    void assemble_startInputsAndNullOutputs() throws Exception {
        Map<String, Object> ir = minimalStartIr();
        IrModelMapping mapping =
                IrModelMapping.filledPlaceholders(
                        IrModelMapping.collectModelNames(ir), "https://test.local", "k");
        Workflow workflow =
                StudioIrSdk.loadWorkflow(
                        ir,
                        IrAssembleContext.builder()
                                .workflowId("wf-start-schema")
                                .modelMapping(mapping)
                                .build());

        com.openjiuwen.core.workflow.CompIOConfig io = startIo(workflow, "node_start");
        @SuppressWarnings("unchecked")
        Map<String, Object> inputs = io.getInputsSchema().getSchema();
        assertThat(inputs)
                .containsEntry("query", "${query}")
                .containsEntry("sys", "${sys}")
                .containsEntry("global_variables", "${global_variables}")
                .containsEntry("account", "${account}");
        assertThat(io.getOutputsSchema())
                .as("Python set_start_comp never passes outputs_schema")
                .isNull();
    }

    /**
     * Asserts schema is only the three reserved defaults.
     *
     * @param node IR start node map
     * @throws Exception reflection failure
     */
    private static void assertDefaultsOnly(Map<String, Object> node) throws Exception {
        assertThat(invokeBuildStartInputsSchema(node))
                .containsExactly(
                        Map.entry("query", "${query}"),
                        Map.entry("sys", "${sys}"),
                        Map.entry("global_variables", "${global_variables}"));
    }

    /**
     * Invokes private {@code buildStartInputsSchema} via reflection.
     *
     * @param node IR start node or null
     * @return built inputs schema
     * @throws Exception reflection failure
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> invokeBuildStartInputsSchema(Map<String, Object> node)
            throws Exception {
        Method m =
                IrWorkflowAssembler.class.getDeclaredMethod("buildStartInputsSchema", Map.class);
        m.setAccessible(true);
        return (Map<String, Object>) m.invoke(null, node);
    }

    /**
     * Reads start node IOConfig from Workflow internals.
     *
     * @param workflow assembled workflow
     * @param startId start component id
     * @return IO config
     * @throws Exception reflection failure
     */
    private static com.openjiuwen.core.workflow.CompIOConfig startIo(
            Workflow workflow, String startId) throws Exception {
        Field f = Workflow.class.getDeclaredField("internal");
        f.setAccessible(true);
        Object raw = f.get(workflow);
        if (!(raw instanceof BaseWorkflow internal)) {
            throw new IllegalStateException("expected BaseWorkflow internal field");
        }
        NodeSpec nc = internal.getConfig().getSpec().getCompConfigs().get(startId);
        assertThat(nc).as("start NodeConfig").isNotNull();
        return nc.getIoConfigs();
    }

    /**
     * Flatten end {@link WorkflowOutput#getResult()} text for containment asserts.
     *
     * @param out workflow output
     * @return answer/result/responseContent text, or empty
     */
    private static String endPayloadText(WorkflowOutput out) {
        return flattenPayload(out.getResult());
    }

    private static String flattenPayload(Object result) {
        if (result == null) {
            return "";
        }
        if (result instanceof CharSequence cs) {
            return cs.toString();
        }
        if (result instanceof Map<?, ?> m) {
            return flattenMapPayload(m);
        }
        if (result instanceof Iterable<?> it) {
            return flattenIterablePayload(it);
        }
        return String.valueOf(result);
    }

    private static String flattenMapPayload(Map<?, ?> m) {
        for (String key : List.of("answer", "result", "responseContent", "content", "text")) {
            Object v = m.get(key);
            if (v != null && !String.valueOf(v).isBlank()) {
                return String.valueOf(v);
            }
        }
        Object uf = m.get("userFields");
        if (uf instanceof Map<?, ?> nested) {
            String text = flattenMapPayload(nested);
            if (!text.isBlank()) {
                return text;
            }
        }
        return String.valueOf(m);
    }

    private static String flattenIterablePayload(Iterable<?> it) {
        StringBuilder sb = new StringBuilder();
        for (Object item : it) {
            String part = flattenPayload(unwrapPayload(item));
            if (part.isBlank()) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(part);
        }
        return sb.toString();
    }

    private static Object unwrapPayload(Object item) {
        try {
            return item.getClass().getMethod("getPayload").invoke(item);
        } catch (ReflectiveOperationException ignored) {
            return item;
        }
    }

    /**
     * Minimal start→message→end IR: message echoes {@code {{query}}} from start systemFields.
     *
     * @return IR map
     */
    private static Map<String, Object> minimalStartMessageEndIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-start-query-exec");
        ir.put("components", List.of(queryStartNode(), queryEchoMessageNode(), queryEchoEndNode()));
        ir.put(
                "connections",
                List.of(
                        linearEdge("node_start", "node_echo"),
                        linearEdge("node_echo", "node_end")));
        return ir;
    }

    private static Map<String, Object> queryStartNode() {
        Map<String, Object> queryField =
                Map.of("sourceType", "input", "id", "query", "type", "string", "required", true);
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("id", "node_start");
        start.put("type", "jiuwen.start");
        start.put(
                "configs",
                Map.of(
                        "systemFields",
                        Map.of("inputs", List.of(queryField), "outputs", List.of(queryField)),
                        "userFields",
                        emptyIoFields()));
        start.put("inputs", Map.of("userFields", Map.of(), "systemFields", Map.of("query", "")));
        start.put("outputs", Map.of("userFields", Map.of(), "systemFields", Map.of("query", "")));
        return start;
    }

    private static Map<String, Object> queryEchoMessageNode() {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", "node_echo");
        message.put("type", "jiuwen.message");
        message.put(
                "configs",
                Map.of(
                        "template",
                        "{{query}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(refField("query", "${node_start.systemFields.query}")),
                                "outputs",
                                List.of()),
                        "systemFields",
                        emptyIoFields()));
        message.put(
                "inputs",
                Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        message.put("outputs", Map.of("result", ""));
        return message;
    }

    private static Map<String, Object> queryEchoEndNode() {
        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{result}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(refField("result", "${node_echo.result}")),
                                "outputs",
                                List.of()),
                        "systemFields",
                        emptyIoFields(),
                        "isStreamOut",
                        false));
        end.put("inputs", Map.of("userFields", Map.of("result", "${node_echo.result}")));
        end.put("outputs", Map.of("responseContent", ""));
        return end;
    }

    private static Map<String, Object> emptyIoFields() {
        return Map.of("inputs", List.of(), "outputs", List.of());
    }

    private static Map<String, Object> refField(String id, String value) {
        return Map.of("sourceType", "ref", "id", id, "type", "string", "value", value);
    }

    private static Map<String, Object> linearEdge(String from, String to) {
        return Map.of(
                "source",
                Map.of("componentId", from),
                "target",
                Map.of("componentId", to));
    }

    /**
     * Minimal start→end IR with placeholder start outputs and account userField.
     *
     * @return IR map
     */
    private static Map<String, Object> minimalStartIr() {
        Map<String, Object> start = new LinkedHashMap<>();
        start.put("id", "node_start");
        start.put("type", "jiuwen.start");
        start.put(
                "configs",
                Map.of(
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(Map.of("id", "account", "type", "string")),
                                "outputs",
                                List.of())));
        start.put("inputs", Map.of("userFields", Map.of("account", "")));
        // Studio often ships placeholder outputs; assembler must still pass null outputsSchema.
        start.put("outputs", Map.of("userFields", Map.of("account", ""), "systemFields", Map.of()));

        Map<String, Object> end = new LinkedHashMap<>();
        end.put("id", "node_end");
        end.put("type", "jiuwen.end");
        end.put(
                "configs",
                Map.of(
                        "responseMode",
                        "directResponse",
                        "responseTemplate",
                        "{{result}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(Map.of("id", "result", "type", "string")),
                                "outputs",
                                List.of())));
        end.put(
                "inputs",
                Map.of("userFields", Map.of("result", "${node_start.userFields.account}")));

        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "wf-start-schema");
        ir.put("components", List.of(start, end));
        ir.put(
                "connections",
                List.of(
                        Map.of(
                                "source",
                                Map.of("componentId", "node_start"),
                                "target",
                                Map.of("componentId", "node_end"))));
        assertThat(IrModelMapping.collectModelNames(ir)).isEqualTo(Set.of());
        return ir;
    }
}
