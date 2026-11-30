/*
 * Copyright (c) Huawei Technologies Co., Ltd. 2026-2026. All rights reserved.
 */

package com.openjiuwen.studio.dsl.ir;

import static org.assertj.core.api.Assertions.assertThat;

import com.openjiuwen.studio.dsl.adapter.AbstractStudioNode;
import com.openjiuwen.studio.dsl.flowend.FlowEndConfig;
import com.openjiuwen.studio.dsl.nodes.FlowMessageNode;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FEAT-031 config-fidelity: projection from parsed node configs, redaction allowlist, mismatch.
 *
 * @since 0.1.1
 */
class IrNodeConfigFidelityTest {
    @Test
    void assembleProjectsMessageAndEndFromHeldConfigs() {
        Map<String, Object> ir = fidelityIr();
        IrAssembleResult result =
                StudioIrSdk.loadResult(ir, IrAssembleContext.builder().workflowId("cfg-fidelity").build());
        IrAssembleTopologySnapshot snap = IrAssembleTopologySnapshot.from(result, ir);

        assertThat(snap.nodeConfigs().get("node_echo").get("template")).isEqualTo("hello-{{query}}");
        assertThat(snap.nodeConfigs().get("node_end").get("responseTemplate")).isEqualTo("{{result}}");
        assertThat(snap.nodeConfigs().get("node_echo")).doesNotContainKey("userFields");

        assertThat(IrDeclarationFidelity.diffAgainstIr(snap, ir)).isEmpty();
    }

    @Test
    void projectionReadsNestedJsonTypesAndRefs() {
        Map<String, Object> held =
                Map.of(
                        "template",
                        "hi",
                        "nested",
                        Map.of("n", 1, "flag", true, "ref", "${node_start.query}"),
                        "list",
                        List.of("a", 2));
        Map<String, Object> projected = AbstractStudioNode.projectConfigs(held);
        assertThat(projected.get("template")).isEqualTo("hi");
        @SuppressWarnings("unchecked")
        Map<String, Object> nested = (Map<String, Object>) projected.get("nested");
        assertThat(nested)
                .containsEntry("n", 1)
                .containsEntry("flag", true)
                .containsEntry("ref", "${node_start.query}");
        assertThat(projected.get("list")).isEqualTo(List.of("a", 2));
    }

    @Test
    void maxTokensNotRedactedButApiKeyIs() {
        Map<String, Object> held = new LinkedHashMap<>();
        held.put("max_tokens", 256);
        held.put("apiKey", "secret-value");
        held.put("api_key", "also-secret");
        held.put("api-key", "hyphen-secret");
        held.put("access_token", "tok");
        held.put("token", "cust-tok");
        held.put("x-auth-token", "x-tok");
        held.put(
                "extension",
                Map.of("api-key", "nested-secret", "token", "nested-tok", "max_tokens", 64));
        Map<String, Object> projected = AbstractStudioNode.projectConfigs(held);
        assertThat(projected.get("max_tokens")).isEqualTo(256);
        assertThat(projected.get("apiKey")).isEqualTo("<redacted>");
        assertThat(projected.get("api_key")).isEqualTo("<redacted>");
        assertThat(projected.get("api-key")).isEqualTo("<redacted>");
        assertThat(projected.get("access_token")).isEqualTo("<redacted>");
        assertThat(projected.get("token")).isEqualTo("<redacted>");
        assertThat(projected.get("x-auth-token")).isEqualTo("<redacted>");
        @SuppressWarnings("unchecked")
        Map<String, Object> extension = (Map<String, Object>) projected.get("extension");
        assertThat(extension.get("api-key")).isEqualTo("<redacted>");
        assertThat(extension.get("token")).isEqualTo("<redacted>");
        assertThat(extension.get("max_tokens")).isEqualTo(64);
    }

    @Test
    void messageNodeProjectionComesFromParsedConfigNotRawIrDump() {
        Map<String, Object> irConfigs =
                Map.of(
                        "template",
                        "t1",
                        "enable_history",
                        false,
                        "userFields",
                        Map.of("inputs", List.of()),
                        "apiKey",
                        "k");
        FlowMessageNode node = FlowMessageNode.fromConfigs("m1", irConfigs);
        assertThat(node.assembledConfigs())
                .containsEntry("template", "t1")
                .containsEntry("enable_history", false)
                .doesNotContainKey("userFields")
                .doesNotContainKey("apiKey");
    }

    @Test
    void diffAgainstIrReportsWhenNodeProjectionDiverges() {
        Map<String, Object> ir = fidelityIr();
        IrAssembleResult result =
                StudioIrSdk.loadResult(ir, IrAssembleContext.builder().workflowId("cfg-fidelity").build());
        IrAssembleTopologySnapshot good = IrAssembleTopologySnapshot.from(result, ir);
        assertThat(IrDeclarationFidelity.diffAgainstIr(good, ir)).isEmpty();

        Map<String, Map<String, Object>> mutated = new LinkedHashMap<>(good.nodeConfigs());
        Map<String, Object> echo = new LinkedHashMap<>(mutated.get("node_echo"));
        echo.put("template", "WRONG");
        mutated.put("node_echo", echo);
        IrAssembleTopologySnapshot bad =
                new IrAssembleTopologySnapshot(
                        good.workflowId(),
                        good.componentIds(),
                        good.startId(),
                        good.endId(),
                        good.edges(),
                        good.streamEdges(),
                        good.crossCutting(),
                        good.modelNames(),
                        good.workflowStreaming(),
                        mutated);
        List<String> diffs = IrDeclarationFidelity.diffAgainstIr(bad, ir);
        assertThat(diffs.stream().anyMatch(s -> s.contains("nodeConfigs mismatch for node_echo"))).isTrue();
    }

    /**
     * M27 / Python {@code IRConverter._create_component}:
     * {@code if "name" not in configs and node_name: configs["name"] = node_name}.
     */
    @Test
    void nodeLevelNameIsInjectedIntoHeldConfigs() {
        Map<String, Object> ir = namedFidelityIr();
        IrAssembleResult result =
                StudioIrSdk.loadResult(ir, IrAssembleContext.builder().workflowId("cfg-name").build());
        IrAssembleTopologySnapshot snap = IrAssembleTopologySnapshot.from(result, ir);

        Map<String, Object> endHeld = snap.nodeConfigs().get("node_end");
        assertThat(endHeld).containsEntry("name", "结束节点");
        // End reads the canvas name instead of falling back to the node id.
        assertThat(FlowEndConfig.fromNodeConfigs(endHeld, "node_end").nodeName()).isEqualTo("结束节点");
        assertThat(IrDeclarationFidelity.diffAgainstIr(snap, ir)).isEmpty();
    }

    /**
     * Python keeps a configs-level {@code name} untouched ({@code "name" not in configs}).
     */
    @Test
    void declaredConfigsNameWinsOverNodeName() {
        Map<String, Object> ir = namedFidelityIr();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> components = (List<Map<String, Object>>) ir.get("components");
        Map<String, Object> endNode = components.stream()
                .filter(c -> "node_end".equals(c.get("id")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> declared = new LinkedHashMap<>(
                (Map<String, Object>) endNode.get("configs"));
        declared.put("name", "声明名");
        endNode.put("configs", declared);

        IrAssembleResult result = StudioIrSdk.loadResult(
                ir, IrAssembleContext.builder().workflowId("cfg-name-declared").build());
        IrAssembleTopologySnapshot snap = IrAssembleTopologySnapshot.from(result, ir);

        assertThat(snap.nodeConfigs().get("node_end")).containsEntry("name", "声明名");
        assertThat(IrDeclarationFidelity.diffAgainstIr(snap, ir)).isEmpty();
    }

    /**
     * Minimal start→message→end IR with canvas node names declared beside {@code configs}.
     *
     * @return IR map
     */
    private static Map<String, Object> namedFidelityIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "cfg-name");
        ir.put("workflowName", "cfg-name");
        Map<String, Object> start = new LinkedHashMap<>(startNode());
        start.put("name", "开始节点");
        Map<String, Object> echo = new LinkedHashMap<>(echoNode());
        echo.put("name", "消息节点");
        Map<String, Object> end = new LinkedHashMap<>(endNode());
        end.put("name", "结束节点");
        ir.put("components", List.of(start, echo, end));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_echo"),
                        edge("node_echo", "node_end")));
        ir.put("metadata", Map.of());
        return ir;
    }

    /**
     * Minimal start→message→end IR for config projection.
     *
     * @return IR map
     */
    private static Map<String, Object> fidelityIr() {
        Map<String, Object> ir = new LinkedHashMap<>();
        ir.put("schemaVersion", "0.6.0");
        ir.put("workflowVersion", "0.6.0");
        ir.put("workflowId", "cfg-fidelity");
        ir.put("workflowName", "cfg-fidelity");
        ir.put("components", List.of(startNode(), echoNode(), endNode()));
        ir.put(
                "connections",
                List.of(
                        edge("node_start", "node_echo"),
                        edge("node_echo", "node_end")));
        ir.put("metadata", Map.of());
        return ir;
    }

    /**
     * Build the start component for the fidelity fixture.
     *
     * @return start component
     */
    private static Map<String, Object> startNode() {
        return Map.of(
                "id",
                "node_start",
                "type",
                "jiuwen.start",
                "configs",
                Map.of("systemFields", emptyFields(), "userFields", emptyFields()));
    }

    /**
     * Build the message component for the fidelity fixture.
     *
     * @return message component
     */
    private static Map<String, Object> echoNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_echo");
        node.put("type", "jiuwen.message");
        node.put(
                "configs",
                Map.of(
                        "template",
                        "hello-{{query}}",
                        "userFields",
                        Map.of(
                                "inputs",
                                List.of(refField("query", "${node_start.systemFields.query}")),
                                "outputs",
                                List.of()),
                        "systemFields",
                        emptyFields()));
        node.put("inputs", Map.of("userFields", Map.of("query", "${node_start.systemFields.query}")));
        node.put("outputs", Map.of("result", ""));
        return node;
    }

    /**
     * Build the end component for the fidelity fixture.
     *
     * @return end component
     */
    private static Map<String, Object> endNode() {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", "node_end");
        node.put("type", "jiuwen.end");
        node.put(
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
                        emptyFields(),
                        "isStreamOut",
                        true));
        node.put("inputs", Map.of("userFields", Map.of("result", "${node_echo.result}")));
        node.put("outputs", Map.of("responseContent", ""));
        return node;
    }

    /**
     * Empty userFields / systemFields block with no inputs or outputs.
     *
     * @return empty user/system fields block
     */
    private static Map<String, Object> emptyFields() {
        return Map.of("inputs", List.of(), "outputs", List.of());
    }

    /**
     * Build a ref-typed user field declaration.
     *
     * @param id field id
     * @param value ref value
     * @return field declaration
     */
    private static Map<String, Object> refField(String id, String value) {
        return Map.of("sourceType", "ref", "id", id, "type", "string", "value", value);
    }

    /**
     * Build a linear connection between two components.
     *
     * @param from source component id
     * @param to target component id
     * @return connection
     */
    private static Map<String, Object> edge(String from, String to) {
        return Map.of(
                "source",
                Map.of("componentId", from),
                "target",
                Map.of("componentId", to));
    }
}
